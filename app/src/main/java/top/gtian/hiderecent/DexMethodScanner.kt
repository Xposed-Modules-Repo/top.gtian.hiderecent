package top.gtian.hiderecent

import java.io.File
import java.util.zip.ZipFile

/**
 * 直接解析 APK 内 classes*.dex 的 method_ids，按「返回类型 + 参数类型」查找目标方法。
 *
 * 这是自检索方案的另一半：不假设任何 R8 改名后的类名（ko.a / f7 / tm7 等），
 * 也不依赖 ClassLoader 的隐藏 API，而是从 dex 结构里按稳定类型签名找出真正的加载方法。
 *
 * 例：在 ColorOS 17.5.5 上查找
 *   (int, boolean) -> com.android.quickstep.RecentTasksList$TaskLoadResult
 * 会命中 com.android.quickstep.e.i / defpackage.ym7.i（以及抽象基类 g.i）。
 */
internal object DexMethodScanner {

    data class MethodRef(val className: String, val methodName: String)

    private const val HEADER_SIZE = 0x70

    /** 最近一次扫描的诊断信息，便于实机排查（路径 / dex 数 / 命中） */
    @Volatile
    var lastDiagnostics: String = ""

    fun findMethods(
        apkPaths: List<String>,
        returnDesc: String,
        paramDescs: List<String>
    ): List<MethodRef> {
        val out = LinkedHashSet<MethodRef>()
        val diag = StringBuilder()
        diag.append("pathCount=").append(apkPaths.size)
        for (path in apkPaths) {
            if (path.isBlank()) continue
            val file = File(path)
            diag.append(" [").append(path).append(" exists=").append(file.isFile).append("]")
            if (!file.isFile) continue
            try {
                ZipFile(file).use { zip ->
                    val entries = zip.entries()
                    var dexCount = 0
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val name = entry.name
                        if (name.startsWith("classes") && name.endsWith(".dex")) {
                            dexCount++
                            val bytes = zip.getInputStream(entry).use { it.readBytes() }
                            val hit = scanDex(bytes, returnDesc, paramDescs, out)
                            diag.append(" {").append(name).append(":").append(bytes.size)
                                .append("B,hit=").append(hit).append("}")
                        }
                    }
                    diag.append(" dexCount=").append(dexCount)
                }
            } catch (t: Throwable) {
                // 单个 APK 读不了不影响其它 APK / 后续回退
                diag.append(" <err:").append(t.javaClass.simpleName).append(":").append(t.message).append(">")
            }
        }
        diag.append(" refs=").append(out.size)
        lastDiagnostics = diag.toString()
        return out.toList()
    }

    private fun scanDex(
        bytes: ByteArray,
        returnDesc: String,
        paramDescs: List<String>,
        out: MutableSet<MethodRef>
    ): Int {
        if (bytes.size < HEADER_SIZE || bytes[0] != 'd'.code.toByte()) return -1

        fun u1(off: Int): Int = bytes[off].toInt() and 0xff
        fun u2(off: Int): Int = u1(off) or (u1(off + 1) shl 8)
        fun u4(off: Int): Int =
            u1(off) or (u1(off + 1) shl 8) or (u1(off + 2) shl 16) or (u1(off + 3) shl 24)

        val stringIdsSize = u4(0x38)
        val stringIdsOff = u4(0x3C)
        val typeIdsSize = u4(0x40)
        val typeIdsOff = u4(0x44)
        val protoIdsOff = u4(0x4C)
        val methodIdsSize = u4(0x58)
        val methodIdsOff = u4(0x5C)

        val stringCache = HashMap<Int, String>()

        fun stringAt(index: Int): String {
            stringCache[index]?.let { return it }
            val dataOff = u4(stringIdsOff + index * 4)
            var p = dataOff
            // 跳过 uleb128 字符数
            while (true) {
                val b = u1(p)
                p++
                if (b and 0x80 == 0) break
            }
            var end = p
            while (end < bytes.size && bytes[end] != 0.toByte()) end++
            val s = String(bytes, p, end - p, Charsets.UTF_8)
            stringCache[index] = s
            return s
        }

        fun typeAt(index: Int): String = stringAt(u4(typeIdsOff + index * 4))

        var targetType = -1
        var intType = -1
        var boolType = -1
        var i = 0
        while (i < typeIdsSize) {
            val t = typeAt(i)
            when (t) {
                returnDesc -> targetType = i
                "I" -> intType = i
                "Z" -> boolType = i
            }
            i++
        }
        if (targetType < 0) return -1

        val wanted = paramDescs.map {
            when (it) {
                "I" -> intType
                "Z" -> boolType
                else -> -1
            }
        }
        if (wanted.any { it < 0 }) return -2

        var hits = 0
        i = 0
        while (i < methodIdsSize) {
            val base = methodIdsOff + i * 8
            val classIdx = u2(base)
            val protoIdx = u2(base + 2)
            val nameIdx = u4(base + 4)

            val protoBase = protoIdsOff + protoIdx * 12
            val returnTypeIdx = u4(protoBase + 4)
            if (returnTypeIdx != targetType) {
                i++
                continue
            }
            val paramsOff = u4(protoBase + 8)
            val paramCount = if (paramsOff == 0) 0 else u4(paramsOff)
            if (paramCount != wanted.size) {
                i++
                continue
            }
            var matched = true
            var j = 0
            while (j < paramCount) {
                val typeIdx = u2(paramsOff + 4 + j * 2)
                if (typeIdx != wanted[j]) {
                    matched = false
                    break
                }
                j++
            }
            if (matched) {
                out += MethodRef(descriptorToClassName(typeAt(classIdx)), stringAt(nameIdx))
                hits++
            }
            i++
        }
        return hits
    }

    /** "Lcom/android/quickstep/e;" -> "com.android.quickstep.e" */
    private fun descriptorToClassName(desc: String): String =
        if (desc.length >= 2 && desc.startsWith("L") && desc.endsWith(";")) {
            desc.substring(1, desc.length - 1).replace('/', '.')
        } else {
            desc
        }
}
