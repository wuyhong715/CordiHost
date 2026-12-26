package io.github.cordihost.avf

import io.github.cordihost.host.RuntimePolicy
import java.io.EOFException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class AssetSpec(val name: String, val size: Long, val sha256: String)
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
            require(manifest.getInt("format") == 1) { "未知镜像格式" }
            val files = manifest.getJSONObject("files")
            val specs = names.map { name ->
                val entry = files.getJSONObject(name)
                val size = entry.getLong("length")
                val hash = entry.getString("sha256")
                require(hash.matches(specDigest))
                require(if (name == "root.img") size == DISK_SIZE else size in 1..268435456L)
                AssetSpec(name, size, hash)
            }
            val params = manifest.getString("params")
            require(params.length in 1..1024 && "console=hvc0" in params)
            return GuestImage(params, manifest.getString("kernelVersion"), specs)
        }
    }

    fun config(directory: String, memoryMiB: Int, internet: Boolean = false): String {
        require(memoryMiB in RuntimePolicy.memoryChoices)
        return JSONObject()
            .put("kernel", "$directory/kernel")
            .put("initrd", "$directory/initrd")
            .put("params", if (internet) "$params cordihost.public=1" else params)
            .put("disks", JSONArray().put(JSONObject().put("image", "$directory/root.img").put("writable", true)))
            .put("memory_mib", memoryMiB)
            .put("protected", false)
            .put("platform_version", "*")
            .put("console_input_device", "hvc0")
            .toString()
    }
}

/** Hash the logical disk including holes. The caller owns both streams. */
internal fun unpackSparse(
    input: InputStream,
    output: RandomAccessFile,
    entry: AssetSpec,
    onBytes: (Long) -> Unit
) {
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
