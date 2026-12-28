package io.github.cordihost.avf

import io.github.cordihost.host.RuntimePolicy
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.DigestInputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class AssetSpec(
    val name: String,
    val size: Long,
    val sha256: String,
    val packedSize: Long = size,
    val packedSha256: String? = null,
    val gzipMembers: List<Int>? = null
)
data class GuestImage(val params: String, val kernelVersion: String, val files: List<AssetSpec>) {
    companion object {
        const val DISK_SIZE = 4L * 1024 * 1024 * 1024
        val names = listOf("kernel", "initrd", "root.img")
        private val specDigest = Regex("[a-f0-9]{64}")
        private val instanceId = Regex("[a-f0-9]{32}")

        fun folder(uid: Int, instance: String): String {
            require(uid >= 10000 && instance.matches(instanceId))
            return "cordihost-$uid-$instance"
        }

        fun parse(raw: String): GuestImage {
            val manifest = JSONObject(raw)
            val format = manifest.getInt("format")
            require(format in 1..2) { "未知镜像格式" }
            val files = manifest.getJSONObject("files")
            val specs = names.map { name ->
                val entry = files.getJSONObject(name)
                val size = entry.getLong("length")
                val hash = entry.getString("sha256")
                require(hash.matches(specDigest))
                require(if (name == "root.img") size == DISK_SIZE else size in 1..268435456L)
                if (name == "root.img" && format == 2) {
                    require(entry.getString("encoding") == "android-sparse-v1")
                    val packed = entry.getLong("packedLength")
                    val digest = entry.getString("packedSha256")
                    require(packed in 40L..size + 28 + (size / 65536L) * 12 && digest.matches(specDigest))
                    val sizes = if (entry.has("gzipMembers512K")) {
                        val index = entry.getJSONArray("gzipMembers512K")
                        require(index.length().toLong() == (packed - 1) / MemberInputStream.MEMBER + 1)
                        List(index.length()) { Math.toIntExact(index.getLong(it)) }.also {
                            MemberInputStream.validate(packed, it)
                        }
                    } else null
                    AssetSpec(name, size, hash, packed, digest, sizes)
                } else {
                    require(!entry.has("encoding") && !entry.has("gzipMembers512K"))
                    AssetSpec(name, size, hash)
                }
            }
            val params = manifest.getString("params")
            require(params.length in 1..1024 && "console=hvc0" in params)
            return GuestImage(params, manifest.getString("kernelVersion"), specs)
        }
    }

    fun config(directory: String, memoryMiB: Int, internet: Boolean = false,
               protectedVm: Boolean = false): String {
        require(memoryMiB in RuntimePolicy.memoryChoices)
        return JSONObject()
            .put("kernel", "$directory/kernel")
            .put("initrd", "$directory/initrd")
            .put("params", if (internet) "$params cordihost.public=1" else params)
            .put("disks", JSONArray().put(JSONObject().put("image", "$directory/root.img").put("writable", true)))
            .put("memory_mib", memoryMiB)
            .put("protected", protectedVm)
            .put("platform_version", "*")
            .put("console_input_device", "hvc0")
            .toString()
    }
}

/** Legacy images hash the entire logical disk. V2 hashes every sparse
 * header, offset and data block as shipped. CI additionally verifies the
 * original logical hash with AOSP simg2img before booting the same image. */
internal fun unpackSparse(
    input: InputStream,
    output: RandomAccessFile,
    entry: AssetSpec,
    onBytes: (Long) -> Unit
) {
    require(output.length() == 0L && output.filePointer == 0L)
    if (entry.packedSha256 != null) {
        unpackAndroidSparse(input, output, entry, onBytes)
        return
    }
    val hash = MessageDigest.getInstance("SHA-256")
    val block = ByteArray(64 * 1024)
    val zeros = ByteArray(block.size)
    var total = 0L
    while (total < entry.size) {
        val wanted = minOf(block.size.toLong(), entry.size - total).toInt()
        var read = 0
        while (read < wanted) {
            val n = input.read(block, read, wanted - read)
            if (n <= 0) throw EOFException("镜像不完整")
            read += n
        }
        hash.update(block, 0, read)
        if (read == block.size && zeros.contentEquals(block)) output.seek(total + read)
        else output.write(block, 0, read)
        total += read
        onBytes(total)
    }
    check(input.read() == -1) { "镜像大小不符" }
    val actual = hash.digest().joinToString("") { "%02x".format(it) }
    check(actual == entry.sha256) { "镜像校验失败 · ${entry.name}" }
    output.setLength(total)
    output.fd.sync()
}

/** Only the RAW and DONT_CARE chunks produced by guest/sparse.py.
 * DONT_CARE reads as zero because the output must be a new empty file. */
private fun unpackAndroidSparse(
    input: InputStream,
    output: RandomAccessFile,
    entry: AssetSpec,
    onBytes: (Long) -> Unit
) {
    val digest = MessageDigest.getInstance("SHA-256")
    val data = DataInputStream(BufferedInputStream(DigestInputStream(input, digest), 256 * 1024))
    fun word() = java.lang.Short.reverseBytes(data.readShort()).toInt() and 0xffff
    fun unsigned() = Integer.reverseBytes(data.readInt()).toLong() and 0xffffffffL
    fun verify(ok: Boolean) = check(ok) { "稀疏系统盘数据损坏" }

    val block = ByteArray(65536)
    verify(entry.name == "root.img" && entry.size in block.size.toLong()..GuestImage.DISK_SIZE)
    verify(unsigned() == 0xed26ff3aL && word() == 1 && word() == 0)
    verify(word() == 28 && word() == 12 && unsigned() == block.size.toLong())
    val blocks = unsigned()
    verify(blocks * block.size == entry.size)
    val chunks = unsigned()
    verify(chunks in 1L..blocks && unsigned() == 0L)
    var written = 0L
    var packed = 28L
    repeat(chunks.toInt()) {
        val kind = word()
        verify(word() == 0)
        val count = unsigned()
        val chunk = unsigned()
        val size = count * block.size
        verify(count > 0 && size <= entry.size - written && chunk <= entry.packedSize - packed)
        packed += 12
        when (kind) {
            0xcac1 -> {
                verify(chunk == size + 12)
                repeat(count.toInt()) {
                    data.readFully(block)
                    output.write(block)
                    packed += block.size
                    onBytes(packed)
                }
            }
            0xcac3 -> {
                verify(chunk == 12L)
                output.seek(written + size)
            }
            else -> error("不支持的稀疏磁盘数据块")
        }
        written += size
    }
    verify(written == entry.size && packed == entry.packedSize && data.read() == -1)
    val hash = digest.digest().joinToString("") { "%02x".format(it) }
    check(hash == entry.packedSha256) { "镜像校验失败 · ${entry.name}" }
    output.setLength(entry.size)
    output.fd.sync()
    onBytes(entry.packedSize)
}
