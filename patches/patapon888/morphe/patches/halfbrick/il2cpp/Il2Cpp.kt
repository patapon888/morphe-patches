package patapon888.morphe.patches.halfbrick.il2cpp

import app.morphe.patcher.patch.PatchException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/** A method of the game's C# code and where its compiled code starts in the library file. */
internal class Il2CppMethod(val image: String, val type: String, val name: String, val fileOffset: Long)

/**
 * Finds compiled C# methods in a Unity IL2CPP game by class and method name, the way Il2CppDumper does,
 * so a patch doesn't depend on the addresses of one build:
 *  - global-metadata.dat gives each method's class, assembly (image) and token;
 *  - in libil2cpp.so, the code module of that assembly (found through its name) lists the method pointers,
 *    indexed by the token's row number. Pointers are in R_AARCH64_RELATIVE relocations.
 * Supports arm64 libraries and metadata versions 29 to 31 (Unity 2021.2 to 2022/2023).
 */
internal fun findIl2CppMethods(library: File, metadata: File, wanted: Map<String, Set<String>>): List<Il2CppMethod> {
    val md = map(metadata)
    if (md.getInt(0) != 0xFAB11BAF.toInt()) throw PatchException("${metadata.name} is not IL2CPP metadata (encrypted?).")
    val version = md.getInt(4)
    if (version !in 29..31) throw PatchException("Unsupported IL2CPP metadata version $version.")

    fun section(index: Int) = md.getInt(8 + 8 * index) to md.getInt(12 + 8 * index)
    val (strings, _) = section(2)
    val (methods, methodsSize) = section(5)
    val (types, typesSize) = section(19)
    val (images, imagesSize) = section(20)

    fun string(index: Int): String {
        var end = strings + index
        while (md.get(end) != 0.toByte()) end++
        return ByteArray(end - strings - index).also { md.position(strings + index); md.get(it) }.toString(Charsets.UTF_8)
    }

    // Image: nameIndex, assemblyIndex, typeStart, typeCount, ... (40 bytes)
    class Image(val name: String, val typeStart: Int, val typeCount: Int)
    val imageList = (0 until imagesSize / 40).map { val o = images + 40 * it; Image(string(md.getInt(o)), md.getInt(o + 8), md.getInt(o + 12)) }
    val typeStride = typesSize / imageList.sumOf { it.typeCount } // nameIndex is the first field
    // Method: nameIndex, declaringType, returnType, [v31: returnParameterToken,] parameterStart, genericContainerIndex, token, ...
    val methodStride = if (version >= 31) 36 else 32
    val tokenOffset = if (version >= 31) 24 else 20
    if (methodsSize % methodStride != 0) throw PatchException("Unexpected IL2CPP metadata layout.")

    val names = wanted.values.flatten().toSet()
    class Found(val image: String, val type: String, val name: String, val row: Int)
    val found = (0 until methodsSize / methodStride).mapNotNull {
        val o = methods + it * methodStride
        val name = string(md.getInt(o))
        if (name !in names) return@mapNotNull null
        val typeIndex = md.getInt(o + 4)
        val type = string(md.getInt(types + typeIndex * typeStride))
        if (name !in wanted[type].orEmpty()) return@mapNotNull null
        val image = imageList.first { typeIndex >= it.typeStart && typeIndex < it.typeStart + it.typeCount }
        Found(image.name, type, name, md.getInt(o + tokenOffset) and 0xFFFFFF)
    }
    if (found.isEmpty()) return emptyList()

    val elf = Elf(map(library))
    return found.map { method ->
        val module = elf.codeGenModule(method.image)
            ?: throw PatchException("Code module ${method.image} not found in ${library.name}.")
        if (method.row > elf.u32(module + 8)) throw PatchException("${method.type}.${method.name} is out of range.")
        val pointer = elf.pointer(elf.pointer(module + 16) + 8L * (method.row - 1))
        if (pointer == 0L) throw PatchException("${method.type}.${method.name} has no compiled code.")
        Il2CppMethod(method.image, method.type, method.name, elf.fileOffset(pointer))
    }
}

private fun map(file: File): MappedByteBuffer = RandomAccessFile(file, "r").use {
    it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()).order(ByteOrder.LITTLE_ENDIAN) as MappedByteBuffer
}

private class Elf(val so: MappedByteBuffer) {
    private class Load(val address: Long, val offset: Long, val size: Long)
    private val loads = mutableListOf<Load>()
    private val relative = HashMap<Long, Long>() // where -> value
    private val byValue = HashMap<Long, MutableList<Long>>()

    init {
        if (so.getInt(0) != 0x464C457F || so.get(4).toInt() != 2 || so.getShort(18).toInt() != 183)
            throw PatchException("The game library is not an arm64 ELF file.")
        val phOffset = so.getLong(0x20).toInt()
        var dynamic = -1L
        repeat(so.getShort(0x38).toInt()) {
            val p = phOffset + 56 * it
            when (so.getInt(p)) {
                1 -> loads += Load(so.getLong(p + 16), so.getLong(p + 8), so.getLong(p + 32))
                2 -> dynamic = so.getLong(p + 8)
            }
        }
        var rela = 0L
        var relaSize = 0L
        var d = dynamic.toInt()
        while (dynamic >= 0) {
            val tag = so.getLong(d)
            if (tag == 0L) break
            if (tag == 7L && rela == 0L) rela = so.getLong(d + 8)
            if (tag == 8L && relaSize == 0L) relaSize = so.getLong(d + 8)
            d += 16
        }
        if (rela != 0L) {
            val start = fileOffset(rela).toInt()
            for (i in 0 until (relaSize / 24).toInt()) {
                val e = start + 24 * i
                if (so.getLong(e + 8) and 0xFFFFFFFF == 0x403L) { // R_AARCH64_RELATIVE
                    val where = so.getLong(e)
                    val value = so.getLong(e + 16)
                    relative[where] = value
                    byValue.getOrPut(value) { mutableListOf() } += where
                }
            }
        }
    }

    fun fileOffset(address: Long): Long {
        val load = loads.firstOrNull { address >= it.address && address < it.address + it.size }
            ?: throw PatchException("Address 0x%x is not in the game library file.".format(address))
        return address - load.address + load.offset
    }

    private fun address(fileOffset: Long) = loads.first { fileOffset >= it.offset && fileOffset < it.offset + it.size }
        .let { fileOffset - it.offset + it.address }

    fun u32(address: Long) = so.getInt(fileOffset(address).toInt()).toLong() and 0xFFFFFFFF
    fun pointer(address: Long) = relative[address] ?: so.getLong(fileOffset(address).toInt())

    private val modules = HashMap<String, Long?>()

    /** Il2CppCodeGenModule: moduleName, methodPointerCount, methodPointers, ... */
    fun codeGenModule(name: String): Long? = modules.getOrPut(name) { findCodeGenModule(name) }

    private fun findCodeGenModule(name: String): Long? {
        val pattern = byteArrayOf(0) + name.toByteArray() + byteArrayOf(0)
        var i = 0
        val last = so.limit() - pattern.size
        while (i <= last) {
            if (so.get(i + 1) != pattern[1]) { i++; continue }
            var j = 0
            while (j < pattern.size && so.get(i + j) == pattern[j]) j++
            if (j == pattern.size) {
                val module = byValue[address(i + 1L)]?.firstOrNull { relative.containsKey(it + 16) }
                if (module != null) return module
            }
            i++
        }
        return null
    }
}
