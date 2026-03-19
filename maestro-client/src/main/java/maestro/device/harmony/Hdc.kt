package maestro.device.harmony

import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class HdcTarget(
    val serial: String,
)

object Hdc {

    private const val COMMAND_TIMEOUT_MINUTES = 5L
    private val logger = LoggerFactory.getLogger(Hdc::class.java)

    fun listTargets(): List<HdcTarget> {
        return runCommand(listOf("hdc", "list", "targets"))
            .lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .map(::HdcTarget)
    }

    fun hasTarget(serial: String): Boolean {
        return listTargets().any { it.serial == serial }
    }

    fun model(serial: String): String {
        return shell(serial, listOf("param", "get", "const.product.model"))
            .trim()
    }

    fun shell(serial: String, commandParts: List<String>): String {
        return runCommand(listOf("hdc", "-t", serial, "shell") + commandParts)
    }

    fun receiveFile(serial: String, remotePath: String, localFile: File) {
        localFile.parentFile?.mkdirs()
        runCommand(
            listOf(
                "hdc",
                "-t",
                serial,
                "file",
                "recv",
                remotePath,
                localFile.absolutePath,
            )
        )
    }

    private fun runCommand(parts: List<String>): String {
        logger.info("Running hdc command: {}", parts)

        val process = ProcessBuilder(*parts.toTypedArray())
            .redirectErrorStream(true)
            .start()

        val output = process.inputStream.bufferedReader().use { it.readText() }

        if (!process.waitFor(COMMAND_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw TimeoutException("Timed out running command: ${parts.joinToString(" ")}")
        }

        if (process.exitValue() != 0) {
            throw IllegalStateException(
                output.ifBlank { "hdc command failed: ${parts.joinToString(" ")}" }
            )
        }

        return output.trimEnd()
    }
}
