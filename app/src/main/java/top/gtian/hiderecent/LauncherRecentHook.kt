package top.gtian.hiderecent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 桌面进程（ColorOS / OplusLauncher，进程名 com.android.launcher）最近任务过滤。
 *
 * ===== 为什么改成「自检索」=====
 * 以前把反编译得到的 R8 混淆名写死在这里（OplusRecentTasksFilter、ko.a、f7、tm7、
 * filterTask / d / c / h 等）。ColorOS 桌面每次更新，R8 就会重新分配这些短名，
 * 于是模块立刻失效，只能每次跟着改名。
 *
 * 现在不再依赖任何**混淆后的类名/方法名**，只依赖跨版本稳定的「类型 + 结构签名」：
 *
 *  1) 真正的过滤入口是一个返回
 *       com.android.quickstep.RecentTasksList$TaskLoadResult
 *     且参数为 (int, boolean) 的方法（ColorOS 17.5.5 上是 e.i / ym7.i，抽象基类是 g.i）。
 *     这个内部类名由框架/共享代码引用，R8 会保留，跨版本稳定。
 *  2) 运行时解析桌面 APK 的 classes*.dex，按上述签名把该方法找出来（见 DexMethodScanner），
 *     完全不假设它被改名成什么。
 *  3) 在方法返回后，对返回的 TaskLoadResult 列表原地过滤：用类型驱动的递归取包名
 *     （见 RecentTaskPackages），同样不依赖 GroupTask / GroupedTaskInfo 里被改名的字段。
 *  4) 生命周期的稳定锚点用 com.android.quickstep.RecentsActivity（未混淆），
 *     在 onCreate 时注册配置变更广播并刷新名单缓存。
 *
 * 于是：只要 ColorOS 仍走 Quickstep 的 RecentTasksList 加载路径，无论类名怎么混淆都不用改模块。
 */
object LauncherRecentHook {

    private const val TAG = "${Main.TAG}/launch"

    /** 跨版本稳定的 Quickstep 任务加载结果类型（内部类名被共享代码引用，R8 保留） */
    private const val TASK_LOAD_RESULT = "com.android.quickstep.RecentTasksList\$TaskLoadResult"
    private const val TASK_LOAD_RESULT_DESC = "Lcom/android/quickstep/RecentTasksList\$TaskLoadResult;"

    /** 加载方法签名：RecentTasksList$TaskLoadResult xxx(int, boolean) */
    private val LOADER_PARAMS = listOf("I", "Z")

    private val hiddenSnapshot = HiddenPackagesSnapshot()

    private val refreshExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HideRecentTiles-launch-refresh").apply { isDaemon = true }
    }

    private const val SNAPSHOT_REFRESH_SEC = 15L
    private val periodicStarted = AtomicBoolean(false)
    private val periodicExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "HideRecentTiles-launch-periodic").apply { isDaemon = true }
    }

    /** 已完成的发现（避免重复解析 dex） */
    private val discoveryStarted = AtomicBoolean(false)
    private val discoveryAttempts = java.util.concurrent.atomic.AtomicInteger(0)

    /** 最近一次加载任务的 RecentTasksList 实例，用于配置变更后让缓存失效 */
    @Volatile
    private var recentTasksListRef: WeakReference<Any>? = null

    /** 广播接收器强引用，避免被 GC 回收 */
    @Volatile
    private var prefsReceiver: BroadcastReceiver? = null

    fun hook(module: Main, param: PackageLoadedParam) {
        val loader = param.defaultClassLoader
        RecentTaskPackages.configure(loader)

        var count = 0

        // 稳定锚点：RecentsActivity.onCreate → 注册广播 + 刷新名单 + 兜底触发发现
        count += hookRecentsActivity(module, loader)

        // 自检索：解析 dex 找到真正的加载方法并 hook
        count += discoverAndHookLoaders(module, loader, param.applicationInfo)

        // 注册广播接收器（package load 阶段 Application 可能还空，失败也无妨，onCreate/加载时会补）
        registerPrefsReceiver(module)

        // 周期兜底刷新名单（开机早期 remote/provider 可能尚未就绪）
        startPeriodicRefresh(module)
        refreshSnapshotAsync(module, "init")

        module.log(Log.INFO, TAG, "launcher self-discovery hooks=$count")
    }

    // ===== 稳定生命周期锚点 =====

    private fun hookRecentsActivity(module: Main, cl: ClassLoader): Int {
        val cls = try {
            cl.loadClass("com.android.quickstep.RecentsActivity")
        } catch (_: Throwable) {
            module.log(Log.WARN, TAG, "RecentsActivity not found")
            return 0
        }
        val onCreate = cls.declaredMethods.firstOrNull {
            it.name == "onCreate" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Bundle::class.java
        } ?: run {
            module.log(Log.WARN, TAG, "RecentsActivity.onCreate not found")
            return 0
        }
        onCreate.isAccessible = true
        module.hook(onCreate).setId("recents/onCreate").setExceptionMode(
            XposedInterface.ExceptionMode.PROTECTIVE
        ).intercept { chain ->
            HookDecision.evaluateOrProceed(
                proceed = { chain.proceed() },
                onError = { module.log(Log.WARN, TAG, "onCreate fallback: ${it.message}") }
            ) {
                registerPrefsReceiver(module)
                refreshSnapshotAsync(module, "recents-onCreate")
                if (!discoveryStarted.get()) {
                    currentLauncherContext()?.applicationInfo?.let { ai ->
                        discoverAndHookLoaders(module, cl, ai)
                    }
                }
                null
            }
        }
        module.log(Log.INFO, TAG, "hooked stable anchor RecentsActivity.onCreate")
        return 1
    }

    // ===== 自检索：按 dex 结构签名找加载方法 =====

    private fun discoverAndHookLoaders(module: Main, cl: ClassLoader, ai: ApplicationInfo?): Int {
        val info = ai ?: currentLauncherContext()?.applicationInfo
        if (info == null) {
            module.log(Log.WARN, TAG, "no ApplicationInfo, skip dex scan")
            return 0
        }
        if (discoveryStarted.get()) return 0
        if (discoveryAttempts.getAndIncrement() >= 3) {
            return 0
        }

        module.log(
            Log.INFO, TAG,
            "dex scan target pkg=${info.packageName} sourceDir=${info.sourceDir} split=${info.splitSourceDirs?.size}"
        )
        val refs = try {
            DexMethodScanner.findMethods(apkPaths(info), TASK_LOAD_RESULT_DESC, LOADER_PARAMS)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "dex scan failed: ${t.message}")
            emptyList()
        }
        module.log(Log.INFO, TAG, "dex scan: ${DexMethodScanner.lastDiagnostics}")
        if (refs.isEmpty()) {
            module.log(Log.WARN, TAG, "no TaskLoadResult(int,boolean) loader found in dex")
            return 0
        }
        discoveryStarted.set(true)

        val taskLoadResultCls = try {
            cl.loadClass(TASK_LOAD_RESULT)
        } catch (_: Throwable) {
            null
        }

        var hooked = 0
        for (ref in refs) {
            val cls = try {
                cl.loadClass(ref.className)
            } catch (_: Throwable) {
                continue
            }
            val method = cls.declaredMethods.firstOrNull { m ->
                m.name == ref.methodName && m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == Integer.TYPE &&
                    m.parameterTypes[1] == java.lang.Boolean.TYPE &&
                    (taskLoadResultCls == null || taskLoadResultCls.isAssignableFrom(m.returnType))
            } ?: continue
            if (Modifier.isAbstract(method.modifiers)) {
                module.log(Log.INFO, TAG, "skip abstract loader ${ref.className}.${ref.methodName}")
                continue
            }
            method.isAccessible = true
            val id = "loader/${ref.className}.${ref.methodName}"
            try {
                module.hook(method).setId(id).setExceptionMode(
                    XposedInterface.ExceptionMode.PROTECTIVE
                ).intercept { chain ->
                    val result = chain.proceed()
                    chain.thisObject?.let { recentTasksListRef = WeakReference(it) }
                    var hidden = hiddenSnapshot.get()
                    if (hidden.isEmpty()) {
                        // 首次打开最近任务时快照可能还没就绪：在后台线程同步读一次（provider 会拉起模块进程）
                        hidden = runCatching { module.hiddenPackages }.getOrDefault(hidden)
                        if (hidden.isNotEmpty()) hiddenSnapshot.replace(hidden)
                    }
                    if (hidden.isNotEmpty()) {
                        val removed = RecentTaskListFilter.filterInPlace(result, hidden)
                        if (removed > 0) {
                            module.log(
                                Log.INFO, TAG,
                                "filtered $removed task group(s) via ${ref.className}.${ref.methodName}"
                            )
                        }
                        // 关键：RecentTasksList 会把上一次的结果并进自己的缓存字段（e.q / g.k 等），
                        // 早期快照为空时混进去的隐藏任务不会因新列表过滤而消失，必须把这些字段也清一遍。
                        val stale = chain.thisObject?.let {
                            filterInstanceCollections(module, it, hidden)
                        } ?: 0
                        if (stale > 0) {
                            module.log(Log.INFO, TAG, "filtered $stale stale entry(ies) from cached task lists")
                        }
                    }
                    result
                }
                hooked++
                module.log(Log.INFO, TAG, "hooked task loader ${ref.className}.${ref.methodName}")
                hooked += hookListGetters(module, cls)
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "hook ${ref.className}.${ref.methodName} failed: ${t.message}")
            }
        }
        module.log(Log.INFO, TAG, "self-discovered loaders=${refs.size} hooked=$hooked")
        return hooked
    }

    /**
     * 同时 hook 桌面上「返回任务列表」的无参方法（例如 ColorOS 的 e.c()，被任务栏/快捷切换读取）。
     * 这些方法通常每次返回新的 ArrayList，可安全原地过滤，作为加载点过滤的补充。
     */
    private fun hookListGetters(module: Main, cls: Class<*>): Int {
        var n = 0
        for (m in cls.declaredMethods) {
            if (m.parameterCount != 0) continue
            if (Modifier.isStatic(m.modifiers)) continue
            if (!java.util.Collection::class.java.isAssignableFrom(m.returnType)) continue
            try {
                m.isAccessible = true
                module.hook(m).setId("listGetter/${cls.name}.${m.name}").setExceptionMode(
                    XposedInterface.ExceptionMode.PROTECTIVE
                ).intercept { chain ->
                    val result = chain.proceed()
                    val hidden = hiddenSnapshot.get()
                    if (hidden.isNotEmpty()) {
                        val removed = RecentTaskListFilter.filterInPlace(result, hidden)
                        if (removed > 0) {
                            module.log(Log.INFO, TAG, "filtered $removed from list ${cls.name}.${m.name}")
                        }
                    }
                    result
                }
                n++
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "hook list getter ${cls.name}.${m.name} failed: ${t.message}")
            }
        }
        if (n > 0) module.log(Log.INFO, TAG, "hooked list getters on ${cls.name} x$n")
        return n
    }

    /**
     * 清理 RecentTasksList 实例里已经缓存的任务集合字段（e.q / g.k 等）。
     * 这些字段可能在上一次「快照还没准备好」的加载里混入了隐藏任务，且后续加载会沿用旧值。
     */
    private fun filterInstanceCollections(module: Main, instance: Any, hidden: Set<String>): Int {
        var removed = 0
        var cls: Class<*>? = instance.javaClass
        while (cls != null && cls != Any::class.java) {
            for (f in cls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(instance)
                }.getOrNull() ?: continue
                if (v is MutableCollection<*>) {
                    removed += removeHiddenFromCollection(v, hidden)
                }
            }
            cls = cls.superclass
        }
        return removed
    }

    private fun removeHiddenFromCollection(collection: MutableCollection<*>, hidden: Set<String>): Int {
        val before = collection.size
        try {
            @Suppress("UNCHECKED_CAST")
            val cow = collection as? java.util.concurrent.CopyOnWriteArrayList<Any?>
            if (cow != null) {
                cow.removeIf { RecentTaskPackages.anyHidden(it, hidden) }
            } else {
                @Suppress("UNCHECKED_CAST")
                val list = collection as? MutableList<Any?> ?: return 0
                val iterator = list.listIterator()
                while (iterator.hasNext()) {
                    if (RecentTaskPackages.anyHidden(iterator.next(), hidden)) iterator.remove()
                }
            }
        } catch (_: Throwable) {
            return 0
        }
        return before - collection.size
    }

    private fun apkPaths(ai: ApplicationInfo): List<String> {
        val paths = LinkedHashSet<String>()
        ai.sourceDir?.let(paths::add)
        ai.publicSourceDir?.let(paths::add)
        ai.splitSourceDirs?.forEach { paths.add(it) }
        ai.splitPublicSourceDirs?.forEach { paths.add(it) }
        return paths.toList()
    }

    // ===== 配置变更推送 =====

    private fun registerPrefsReceiver(module: Main) {
        if (prefsReceiver != null) return
        val ctx = currentLauncherContext() ?: run {
            module.log(Log.WARN, TAG, "no Context, prefs receiver not registered yet")
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                val raw = i?.getStringExtra(Main.EXTRA_HIDE)
                if (raw != null) {
                    // 模块进程推送了完整名单：零 IPC 更新内存缓存 + 落盘
                    module.onPrefsPushed(raw)
                    hiddenSnapshot.replace(module.hiddenPackages)
                } else {
                    refreshSnapshotAsync(module, "broadcast-no-extra")
                }
                invalidateCachedTasks(module, "prefs-changed")
            }
        }
        val ok = try {
            ContextCompat.registerReceiver(
                ctx,
                receiver,
                IntentFilter(Main.ACTION_PREFS_CHANGED),
                Main.PREFS_PERMISSION,
                null,
                ContextCompat.RECEIVER_EXPORTED
            )
            true
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "registerReceiver failed: $t")
            false
        }
        if (ok) {
            prefsReceiver = receiver
            module.log(Log.INFO, TAG, "prefs receiver registered")
        }
    }

    /**
     * 让 RecentTasksList 的已缓存结果失效，下次打开最近任务会重新加载 → 重新走我们的过滤。
     *
     * 不依赖混淆方法名（invalidateLoadedTasks 已被改名），而是按字段类型重置：
     * 把类型为 TaskLoadResult 的字段 / AtomicReference 字段置为一个空的 TaskLoadResult。
     */
    private fun invalidateCachedTasks(module: Main, reason: String) {
        val instance = recentTasksListRef?.get() ?: return
        try {
            val loader = instance.javaClass.classLoader
            val tlrCls = loader?.loadClass(TASK_LOAD_RESULT)
            val empty = tlrCls?.getConstructor(
                Integer.TYPE, java.lang.Boolean.TYPE, Integer.TYPE
            )?.newInstance(-1, false, 0)

            var cls: Class<*>? = instance.javaClass
            while (cls != null && cls != Any::class.java) {
                for (f in cls.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    try {
                        f.isAccessible = true
                    } catch (_: Throwable) {
                    }
                    when {
                        tlrCls != null && tlrCls.isAssignableFrom(f.type) -> {
                            if (empty != null) f.set(instance, empty)
                        }
                        java.util.concurrent.atomic.AtomicReference::class.java.isAssignableFrom(f.type) -> {
                            @Suppress("UNCHECKED_CAST")
                            val ref = f.get(instance) as? java.util.concurrent.atomic.AtomicReference<Any?>
                            if (ref != null && empty != null) ref.set(empty)
                        }
                    }
                }
                cls = cls.superclass
            }
            module.log(Log.INFO, TAG, "recents cache invalidated($reason)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "invalidate cache failed($reason): ${t.message}")
        }
    }

    // ===== 缓存刷新 =====

    private fun refreshSnapshotAsync(module: Main, reason: String) {
        refreshExecutor.execute {
            runCatching {
                hiddenSnapshot.replace(module.hiddenPackages)
            }.onFailure {
                module.log(Log.WARN, TAG, "snapshot refresh failed($reason): ${it.message}")
            }
        }
    }

    private fun startPeriodicRefresh(module: Main) {
        if (!periodicStarted.compareAndSet(false, true)) return
        periodicExecutor.scheduleWithFixedDelay({
            runCatching {
                hiddenSnapshot.replace(module.hiddenPackages)
            }.onFailure {
                module.log(Log.WARN, TAG, "periodic refresh failed: ${it.message}")
            }
        }, SNAPSHOT_REFRESH_SEC, SNAPSHOT_REFRESH_SEC, TimeUnit.SECONDS)
    }

    private fun currentLauncherContext(): Context? = try {
        val at = Class.forName("android.app.ActivityThread")
        at.getMethod("currentApplication").invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }
}
