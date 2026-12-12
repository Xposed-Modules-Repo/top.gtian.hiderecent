package top.gtian.hiderecent

import android.app.TaskInfo
import android.content.ComponentName
import android.content.Intent
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 从「任意形状」的最近任务对象里提取包名。
 *
 * 这是自检索方案的核心之一：不再依赖 ColorOS 混淆后的字段名 / 方法名（例如 task1、
 * GroupTask、GroupedTaskInfo.e() 等），而是按**类型**驱动递归：
 *
 *  - Task（com.android.systemui.shared.recents.model.Task，类名稳定）→ 调 getPackageName()
 *  - TaskInfo / Intent / ComponentName（framework 稳定类型）→ 直接取包名
 *  - GroupedTaskInfo（类名稳定）→ 遍历其返回 TaskInfo 的无参方法 / 列表字段
 *  - 桌面自己的包裹类（如 GroupTask 被 R8 改名成 bc4）→ 只递归其「类型有意义」的字段
 *
 * 全部通过反射完成，因此 R8 每次改名都不需要改这里。
 */
internal object RecentTaskPackages {

    private const val MAX_DEPTH = 6
    private const val TASK_CLASS = "com.android.systemui.shared.recents.model.Task"

    private val plans = ConcurrentHashMap<Class<*>, Plan>()

    @Volatile
    private var loader: ClassLoader? = null

    fun configure(classLoader: ClassLoader) {
        loader = classLoader
        plans.clear()
    }

    fun collect(root: Any?): Set<String> {
        if (root == null) return emptySet()
        val out = LinkedHashSet<String>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        walk(root, out, seen, 0)
        return out
    }

    fun anyHidden(root: Any?, hidden: Set<String>): Boolean {
        if (root == null || hidden.isEmpty()) return false
        return collect(root).any { it in hidden }
    }

    private fun walk(value: Any?, out: MutableSet<String>, seen: MutableSet<Any>, depth: Int) {
        if (value == null || depth > MAX_DEPTH) return

        if (value is CharSequence) {
            val s = value.toString()
            if (looksLikePackage(s)) out += s
            return
        }
        if (value is ComponentName) {
            out += value.packageName
            return
        }
        if (value is Intent) {
            (value.component?.packageName ?: value.`package`)?.let { out += it }
            return
        }
        if (value is TaskInfo) {
            addTaskInfo(value, out)
            return
        }
        if (value is Number || value is Boolean || value is Enum<*> || value is Class<*>) return

        if (value is Iterable<*>) {
            if (!seen.add(value)) return
            for (item in value) walk(item, out, seen, depth + 1)
            return
        }
        if (value.javaClass.isArray) {
            if (!seen.add(value)) return
            val n = java.lang.reflect.Array.getLength(value)
            for (i in 0 until n) walk(java.lang.reflect.Array.get(value, i), out, seen, depth + 1)
            return
        }

        val cls = value.javaClass
        if (!seen.add(value)) return

        // Kotlin / AndroidX / framework 的 Pair 只是透明包裹，直接拆开
        if (cls.name == "kotlin.Pair" || cls.name == "android.util.Pair" ||
            cls.name == "androidx.core.util.Pair"
        ) {
            for (f in cls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(value)
                }.getOrNull() ?: continue
                if (v !== value) walk(v, out, seen, depth + 1)
            }
            return
        }

        val plan = planFor(cls)

        // Task 直接取包名即可，避免继续读 icon / thumbnail 之类的大字段
        if (cls.name == TASK_CLASS) {
            invokeString(plan.directPackage, value)?.let(out::add)
            return
        }
        // 其余桌面包裹类：先看有没有 getPackageName()，再按类型递归字段 / TaskInfo 方法
        invokeString(plan.directPackage, value)?.let(out::add)
        for (m in plan.taskInfoGetters) {
            val r = invoke(m, value) ?: continue
            if (r !== value) walk(r, out, seen, depth + 1)
        }
        for (f in plan.fields) {
            val v = read(f, value) ?: continue
            walk(v, out, seen, depth + 1)
        }
    }

    private fun addTaskInfo(taskInfo: TaskInfo, out: MutableSet<String>) {
        taskInfo.baseActivity?.packageName?.let { out += it }
        taskInfo.baseIntent?.component?.packageName?.let { out += it }
        taskInfo.baseIntent?.`package`?.let { out += it }
    }

    private class Plan(
        val directPackage: Method?,
        val taskInfoGetters: Array<Method>,
        val fields: Array<Field>
    )

    private fun planFor(cls: Class<*>): Plan = plans.computeIfAbsent(cls) { buildPlan(it) }

    private fun buildPlan(start: Class<*>): Plan {
        val targetLoader = loader
        val directPackage = findMethod(start) { m ->
            m.parameterCount == 0 && m.name == "getPackageName" &&
                m.returnType == String::class.java
        }
        val taskInfoGetters = allMethods(start).filter { m ->
            m.parameterCount == 0 && TaskInfo::class.java.isAssignableFrom(m.returnType)
        }.toTypedArray()
        val fields = allFields(start).filter { f ->
            !Modifier.isStatic(f.modifiers) && isInterestingType(f.type, targetLoader)
        }.toTypedArray()
        return Plan(directPackage, taskInfoGetters, fields)
    }

    private fun isInterestingType(type: Class<*>, targetLoader: ClassLoader?): Boolean {
        if (type.isPrimitive) return false
        return when {
            type.name == TASK_CLASS -> true
            TaskInfo::class.java.isAssignableFrom(type) -> true
            Intent::class.java.isAssignableFrom(type) -> true
            ComponentName::class.java.isAssignableFrom(type) -> true
            Iterable::class.java.isAssignableFrom(type) -> true
            type.isArray -> true
            type == String::class.java -> false
            else -> targetLoader != null && type.classLoader === targetLoader
        }
    }

    private fun invokeString(method: Method?, target: Any): String? {
        val r = invoke(method, target) as? String ?: return null
        return r.takeIf(::looksLikePackage)
    }

    private fun invoke(method: Method?, target: Any): Any? {
        if (method == null) return null
        return try {
            method.invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun read(field: Field, target: Any): Any? = try {
        field.get(target)
    } catch (_: Throwable) {
        null
    }

    private fun findMethod(start: Class<*>, predicate: (Method) -> Boolean): Method? {
        for (m in allMethods(start)) {
            if (predicate(m)) return m.apply { isAccessible = true }
        }
        return null
    }

    private fun allMethods(start: Class<*>): List<Method> {
        val out = ArrayList<Method>()
        var cls: Class<*>? = start
        while (cls != null && cls != Any::class.java) {
            try {
                out += cls.declaredMethods
            } catch (_: Throwable) {
            }
            cls = cls.superclass
        }
        return out
    }

    private fun allFields(start: Class<*>): List<Field> {
        val out = ArrayList<Field>()
        var cls: Class<*>? = start
        while (cls != null && cls != Any::class.java) {
            try {
                out += cls.declaredFields
            } catch (_: Throwable) {
            }
            cls = cls.superclass
        }
        for (f in out) {
            try {
                f.isAccessible = true
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun looksLikePackage(value: String): Boolean =
        value.length in 3..255 && value.contains('.') && !value.contains('/') && !value.contains(' ')
}
