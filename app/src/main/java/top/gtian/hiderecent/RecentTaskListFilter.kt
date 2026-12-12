package top.gtian.hiderecent

import java.util.ArrayList

/**
 * 运行时无关的任务列表过滤工具。
 *
 * 直接在加载方法返回的列表上原地删除被隐藏的条目：这样能保留厂商私有子类
 * （如 RecentTasksList$TaskLoadResult extends ArrayList），不会触发类型转换异常。
 */
internal object RecentTaskListFilter {

    fun filterInPlace(value: Any?, hidden: Set<String>): Int {
        if (hidden.isEmpty() || value !is MutableList<*>) return 0
        @Suppress("UNCHECKED_CAST")
        val list = value as MutableList<Any?>
        var removed = 0
        return try {
            val iterator = list.listIterator()
            while (iterator.hasNext()) {
                if (RecentTaskPackages.anyHidden(iterator.next(), hidden)) {
                    iterator.remove()
                    removed++
                }
            }
            removed
        } catch (_: Throwable) {
            // 某些 ROM 返回只读 / 代理列表，过滤失败也绝不打断最近任务
            0
        }
    }

    fun filteredArrayList(value: Any?, hidden: Set<String>): ArrayList<Any?>? {
        if (value !is Iterable<*>) return null
        val out = ArrayList<Any?>()
        for (item in value) {
            if (!RecentTaskPackages.anyHidden(item, hidden)) out += item
        }
        return out
    }
}
