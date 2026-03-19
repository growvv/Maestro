package maestro.drivers

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import maestro.*
import maestro.device.DeviceOrientation
import maestro.device.Platform
import maestro.device.harmony.Hdc
import maestro.utils.Metrics
import maestro.utils.MetricsProvider
import maestro.utils.ScreenshotUtils
import maestro.utils.TempFileHandler
import okio.Sink
import okio.buffer
import okio.source
import okio.use
import org.slf4j.LoggerFactory
import java.io.File
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.math.roundToInt

private const val HARMONY_SCREENSHOT_DIFF_THRESHOLD = 0.005

class HarmonyDriver(
    private val deviceId: String,
    private val metricsProvider: Metrics = MetricsProvider.getInstance(),
) : Driver {

    private val logger = LoggerFactory.getLogger(HarmonyDriver::class.java)
    private val mapper = jacksonObjectMapper()
    private val tempFileHandler = TempFileHandler()
    private val metrics = metricsProvider.withPrefix("maestro.driver").withTags(
        mapOf(
            "platform" to "harmony",
            "deviceId" to deviceId,
        )
    )

    private var open = false
    private var cachedDeviceInfo: DeviceInfo? = null
    private val launchTargetCache = mutableMapOf<String, HarmonyLaunchTarget>()

    override fun name(): String {
        return "Harmony Device ($deviceId)"
    }

    override fun open() {
        open = true
    }

    override fun close() {
        open = false
        tempFileHandler.close()
    }

    override fun deviceInfo(): DeviceInfo {
        return cachedDeviceInfo ?: metrics.measured("operation", mapOf("command" to "deviceInfo")) {
            val screenshot = captureScreenshotFile()
            val image = ImageIO.read(screenshot)
                ?: throw IllegalStateException("Unable to decode Harmony screenshot for device info")

            DeviceInfo(
                platform = Platform.ANDROID,
                widthPixels = image.width,
                heightPixels = image.height,
                widthGrid = image.width,
                heightGrid = image.height,
            ).also {
                cachedDeviceInfo = it
            }
        }
    }

    override fun launchApp(
        appId: String,
        launchArguments: Map<String, Any>,
    ) {
        metrics.measured("operation", mapOf("command" to "launchApp", "appId" to appId)) {
            if (!open) {
                open()
            }

            val target = launchTargetCache.getOrPut(appId) {
                resolveLaunchTarget(appId)
            }

            Hdc.shell(
                deviceId,
                listOf(
                    "aa",
                    "start",
                    "-b",
                    appId,
                    "-m",
                    target.moduleName,
                    "-a",
                    target.abilityName,
                )
            )
        }
    }

    override fun stopApp(appId: String) {
        metrics.measured("operation", mapOf("command" to "stopApp", "appId" to appId)) {
            Hdc.shell(deviceId, listOf("aa", "force-stop", appId))
        }
    }

    override fun killApp(appId: String) {
        stopApp(appId)
    }

    override fun clearAppState(appId: String) {
        metrics.measured("operation", mapOf("command" to "clearAppState", "appId" to appId)) {
            if (!isBundleInstalled(appId)) {
                return@measured
            }

            Hdc.shell(deviceId, listOf("bm", "clean", "-n", appId, "-d"))
            Hdc.shell(deviceId, listOf("bm", "clean", "-n", appId, "-c"))
        }
    }

    override fun clearKeychain() = Unit

    override fun tap(point: Point) {
        metrics.measured("operation", mapOf("command" to "tap")) {
            Hdc.shell(
                deviceId,
                listOf("uitest", "uiInput", "click", point.x.toString(), point.y.toString())
            )
        }
    }

    override fun longPress(point: Point) {
        metrics.measured("operation", mapOf("command" to "longPress")) {
            Hdc.shell(
                deviceId,
                listOf("uitest", "uiInput", "longClick", point.x.toString(), point.y.toString())
            )
        }
    }

    override fun pressKey(code: KeyCode) {
        metrics.measured("operation", mapOf("command" to "pressKey", "key" to code.name)) {
            when (code) {
                KeyCode.BACK -> Hdc.shell(deviceId, listOf("uitest", "uiInput", "keyEvent", "Back"))
                KeyCode.HOME -> Hdc.shell(deviceId, listOf("uitest", "uiInput", "keyEvent", "Home"))
                KeyCode.POWER, KeyCode.LOCK -> Hdc.shell(deviceId, listOf("uitest", "uiInput", "keyEvent", "Power"))
                else -> hdcKeyCodeFor(code)?.let { keyCode ->
                    Hdc.shell(deviceId, listOf("uitest", "uiInput", "keyEvent", keyCode.toString()))
                } ?: throw UnsupportedOperationException("Key $code is not supported on Harmony yet")
            }
        }
    }

    override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
        return metrics.measured("operation", mapOf("command" to "contentDescriptor")) {
            val root = mapper.readValue(captureLayoutFile(), HarmonyLayoutNode::class.java).toTreeNode()
            if (excludeKeyboardElements) {
                root.excludeHarmonyKeyboardElements() ?: root
            } else {
                root
            }
        }
    }

    override fun scrollVertical() {
        swipe(SwipeDirection.UP, 400)
    }

    override fun isKeyboardVisible(): Boolean {
        return runCatching {
            contentDescriptor()
                .aggregate()
                .any { node ->
                    listOf(
                        node.attributes["bundleName"],
                        node.attributes["resource-id"],
                        node.attributes["class"],
                    ).any { value ->
                        value?.contains("inputmethod", ignoreCase = true) == true ||
                            value?.contains("keyboard", ignoreCase = true) == true
                    }
                }
        }.getOrDefault(false)
    }

    override fun swipe(start: Point, end: Point, durationMs: Long) {
        metrics.measured("operation", mapOf("command" to "swipe")) {
            val distance = start.distance(end)
            val velocity = if (durationMs <= 0) {
                600
            } else {
                ((distance * 1000f) / durationMs.toFloat()).roundToInt().coerceIn(200, 40000)
            }

            Hdc.shell(
                deviceId,
                listOf(
                    "uitest",
                    "uiInput",
                    "swipe",
                    start.x.toString(),
                    start.y.toString(),
                    end.x.toString(),
                    end.y.toString(),
                    velocity.toString(),
                )
            )
        }
    }

    override fun swipe(swipeDirection: SwipeDirection, durationMs: Long) {
        val info = deviceInfo()
        when (swipeDirection) {
            SwipeDirection.UP -> swipe(
                Point((info.widthGrid * 0.5f).toInt(), (info.heightGrid * 0.7f).toInt()),
                Point((info.widthGrid * 0.5f).toInt(), (info.heightGrid * 0.2f).toInt()),
                durationMs,
            )

            SwipeDirection.DOWN -> swipe(
                Point((info.widthGrid * 0.5f).toInt(), (info.heightGrid * 0.3f).toInt()),
                Point((info.widthGrid * 0.5f).toInt(), (info.heightGrid * 0.8f).toInt()),
                durationMs,
            )

            SwipeDirection.LEFT -> swipe(
                Point((info.widthGrid * 0.8f).toInt(), (info.heightGrid * 0.5f).toInt()),
                Point((info.widthGrid * 0.2f).toInt(), (info.heightGrid * 0.5f).toInt()),
                durationMs,
            )

            SwipeDirection.RIGHT -> swipe(
                Point((info.widthGrid * 0.2f).toInt(), (info.heightGrid * 0.5f).toInt()),
                Point((info.widthGrid * 0.8f).toInt(), (info.heightGrid * 0.5f).toInt()),
                durationMs,
            )
        }
    }

    override fun swipe(elementPoint: Point, direction: SwipeDirection, durationMs: Long) {
        val info = deviceInfo()
        when (direction) {
            SwipeDirection.UP -> swipe(elementPoint, Point(elementPoint.x, (info.heightGrid * 0.2f).toInt()), durationMs)
            SwipeDirection.DOWN -> swipe(elementPoint, Point(elementPoint.x, (info.heightGrid * 0.8f).toInt()), durationMs)
            SwipeDirection.LEFT -> swipe(elementPoint, Point((info.widthGrid * 0.2f).toInt(), elementPoint.y), durationMs)
            SwipeDirection.RIGHT -> swipe(elementPoint, Point((info.widthGrid * 0.8f).toInt(), elementPoint.y), durationMs)
        }
    }

    override fun backPress() {
        pressKey(KeyCode.BACK)
    }

    override fun inputText(text: String) {
        metrics.measured("operation", mapOf("command" to "inputText")) {
            Hdc.shell(deviceId, listOf("uitest", "uiInput", "text", text))
        }
    }

    override fun openLink(link: String, appId: String?, autoVerify: Boolean, browser: Boolean) {
        metrics.measured("operation", mapOf("command" to "openLink", "appId" to appId, "autoVerify" to autoVerify.toString(), "browser" to browser.toString())) {
            val command = if (browser) {
                listOf(
                    "aa",
                    "start",
                    "-U",
                    link,
                    "-b",
                    HARMONY_BROWSER_BUNDLE,
                    "-m",
                    HARMONY_BROWSER_MODULE,
                    "-a",
                    HARMONY_BROWSER_ABILITY,
                )
            } else {
                listOf("aa", "start", "-U", link)
            }

            Hdc.shell(deviceId, command)

            if (autoVerify) {
                logger.warn("autoVerify is not supported on Harmony yet; continuing without chooser automation")
            }
        }
    }

    override fun hideKeyboard() {
        if (isKeyboardVisible()) {
            backPress()
        }
    }

    override fun takeScreenshot(out: Sink, compressed: Boolean) {
        metrics.measured("operation", mapOf("command" to "takeScreenshot")) {
            val screenshot = captureScreenshotFile()
            out.buffer().use { sink ->
                screenshot.source().buffer().use { source ->
                    sink.writeAll(source)
                }
            }
        }
    }

    override fun startScreenRecording(out: Sink): ScreenRecording {
        throw UnsupportedOperationException("Screen recording is not supported on Harmony yet")
    }

    override fun setLocation(latitude: Double, longitude: Double) {
        throw UnsupportedOperationException("Location mocking is not supported on Harmony yet")
    }

    override fun setOrientation(orientation: DeviceOrientation) {
        throw UnsupportedOperationException("Orientation control is not supported on Harmony yet")
    }

    override fun eraseText(charactersToErase: Int) {
        metrics.measured("operation", mapOf("command" to "eraseText", "charactersToErase" to charactersToErase.toString())) {
            repeat(charactersToErase.coerceAtLeast(0)) {
                Hdc.shell(deviceId, listOf("uitest", "uiInput", "keyEvent", HARMONY_KEYCODE_DEL.toString()))
            }
        }
    }

    override fun setProxy(host: String, port: Int) {
        throw UnsupportedOperationException("Proxy configuration is not supported on Harmony yet")
    }

    override fun resetProxy() = Unit

    override fun isShutdown(): Boolean {
        return !open
    }

    override fun isUnicodeInputSupported(): Boolean {
        return true
    }

    override fun waitUntilScreenIsStatic(timeoutMs: Long): Boolean {
        return metrics.measured("operation", mapOf("command" to "waitUntilScreenIsStatic", "timeoutMs" to timeoutMs.toString())) {
            ScreenshotUtils.waitUntilScreenIsStatic(timeoutMs, HARMONY_SCREENSHOT_DIFF_THRESHOLD, this)
        }
    }

    override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? {
        return metrics.measured("operation", mapOf("command" to "waitForAppToSettle", "appId" to appId.toString())) {
            ScreenshotUtils.waitForAppToSettle(initialHierarchy, this, timeoutMs)
        }
    }

    override fun capabilities(): List<Capability> {
        return emptyList()
    }

    override fun setPermissions(appId: String, permissions: Map<String, String>) {
        logger.warn("setPermissions is not supported on Harmony devices yet for {}", appId)
    }

    override fun addMedia(mediaFiles: List<File>) {
        throw UnsupportedOperationException("addMedia is not supported on Harmony yet")
    }

    override fun isAirplaneModeEnabled(): Boolean {
        logger.warn("Airplane mode queries are not supported on Harmony devices yet")
        return false
    }

    override fun setAirplaneMode(enabled: Boolean) {
        throw UnsupportedOperationException("Airplane mode is not supported on Harmony yet")
    }

    private fun captureScreenshotFile(): File {
        val localFile = tempFileHandler.createTempFile(prefix = "maestro-harmony-", suffix = ".png")
        val remotePath = "/data/local/tmp/maestro-${UUID.randomUUID()}.png"
        Hdc.shell(deviceId, listOf("uitest", "screenCap", "-p", remotePath))
        Hdc.receiveFile(deviceId, remotePath, localFile)
        return localFile
    }

    private fun captureLayoutFile(): File {
        val localFile = tempFileHandler.createTempFile(prefix = "maestro-harmony-", suffix = ".json")
        val remotePath = "/data/local/tmp/maestro-${UUID.randomUUID()}.json"
        Hdc.shell(deviceId, listOf("uitest", "dumpLayout", "-p", remotePath))
        Hdc.receiveFile(deviceId, remotePath, localFile)
        return localFile
    }

    private fun resolveLaunchTarget(appId: String): HarmonyLaunchTarget {
        val dump = Hdc.shell(deviceId, listOf("bm", "dump", "-n", appId))
        val root = mapper.readTree(normalizeBundleDumpOutput(dump))

        val moduleName = root.requiredText("entryModuleName", appId)
        val abilityName = root.requiredText("mainElementName", appId)
            .substringAfterLast('.')

        return HarmonyLaunchTarget(
            moduleName = moduleName,
            abilityName = abilityName,
        )
    }

    private fun isBundleInstalled(appId: String): Boolean {
        return runCatching {
            Hdc.shell(deviceId, listOf("bm", "dump", "-n", appId))
            true
        }.getOrDefault(false)
    }

    private fun normalizeBundleDumpOutput(rawOutput: String): String {
        val trimmed = rawOutput.trim()
        if (trimmed.startsWith("{")) {
            return trimmed
        }

        val jsonStart = trimmed.indexOf('{')
        if (jsonStart >= 0) {
            return trimmed.substring(jsonStart)
        }

        throw IllegalStateException("Unable to parse Harmony bundle dump output: $trimmed")
    }

    private fun JsonNode.requiredText(fieldName: String, appId: String): String {
        return path(fieldName).asText("")
            .ifBlank {
                throw IllegalStateException("Unable to resolve $fieldName for Harmony bundle $appId")
            }
    }

    private fun hdcKeyCodeFor(code: KeyCode): Int? {
        return when (code) {
            KeyCode.ENTER -> HARMONY_KEYCODE_ENTER
            KeyCode.BACKSPACE -> HARMONY_KEYCODE_DEL
            KeyCode.VOLUME_UP -> HARMONY_KEYCODE_VOLUME_UP
            KeyCode.VOLUME_DOWN -> HARMONY_KEYCODE_VOLUME_DOWN
            KeyCode.REMOTE_UP -> HARMONY_KEYCODE_DPAD_UP
            KeyCode.REMOTE_DOWN -> HARMONY_KEYCODE_DPAD_DOWN
            KeyCode.REMOTE_LEFT -> HARMONY_KEYCODE_DPAD_LEFT
            KeyCode.REMOTE_RIGHT -> HARMONY_KEYCODE_DPAD_RIGHT
            KeyCode.REMOTE_CENTER -> HARMONY_KEYCODE_DPAD_CENTER
            KeyCode.REMOTE_PLAY_PAUSE -> HARMONY_KEYCODE_MEDIA_PLAY_PAUSE
            KeyCode.REMOTE_STOP -> HARMONY_KEYCODE_MEDIA_STOP
            KeyCode.REMOTE_NEXT -> HARMONY_KEYCODE_MEDIA_NEXT
            KeyCode.REMOTE_PREVIOUS -> HARMONY_KEYCODE_MEDIA_PREVIOUS
            KeyCode.REMOTE_REWIND -> HARMONY_KEYCODE_MEDIA_REWIND
            KeyCode.REMOTE_FAST_FORWARD -> HARMONY_KEYCODE_MEDIA_FAST_FORWARD
            KeyCode.ESCAPE -> HARMONY_KEYCODE_ESCAPE
            KeyCode.TAB -> HARMONY_KEYCODE_TAB
            KeyCode.REMOTE_BUTTON_A -> HARMONY_KEYCODE_BUTTON_A
            KeyCode.REMOTE_BUTTON_B -> HARMONY_KEYCODE_BUTTON_B
            KeyCode.REMOTE_MENU -> HARMONY_KEYCODE_MENU
            KeyCode.REMOTE_SYSTEM_NAVIGATION_UP -> {
                logger.warn("HarmonyOS does not expose a dedicated SYSTEM_NAVIGATION_UP keycode; using DPAD_UP fallback")
                HARMONY_KEYCODE_DPAD_UP
            }
            KeyCode.REMOTE_SYSTEM_NAVIGATION_DOWN -> {
                logger.warn("HarmonyOS does not expose a dedicated SYSTEM_NAVIGATION_DOWN keycode; using DPAD_DOWN fallback")
                HARMONY_KEYCODE_DPAD_DOWN
            }
            KeyCode.TV_INPUT -> {
                logger.warn("HarmonyOS does not expose a dedicated TV_INPUT keycode; using TV fallback")
                HARMONY_KEYCODE_TV
            }
            KeyCode.TV_INPUT_HDMI_1 -> {
                logger.warn("HarmonyOS does not expose HDMI source keycodes; using TV fallback for HDMI 1")
                HARMONY_KEYCODE_TV
            }
            KeyCode.TV_INPUT_HDMI_2 -> {
                logger.warn("HarmonyOS does not expose HDMI source keycodes; using TV2 fallback for HDMI 2")
                HARMONY_KEYCODE_TV2
            }
            KeyCode.TV_INPUT_HDMI_3 -> {
                logger.warn("HarmonyOS does not expose HDMI source keycodes; using VIDEO fallback for HDMI 3")
                HARMONY_KEYCODE_VIDEO
            }
            KeyCode.BACK,
            KeyCode.HOME,
            KeyCode.LOCK,
            KeyCode.POWER,
            -> null
        }
    }

    private fun TreeNode.excludeHarmonyKeyboardElements(): TreeNode? {
        val bundleName = attributes["bundleName"]
        if (bundleName?.contains("inputmethod", ignoreCase = true) == true) {
            return null
        }

        val filteredChildren = children.mapNotNull { it.excludeHarmonyKeyboardElements() }
        return copy(children = filteredChildren)
    }
}

private data class HarmonyLaunchTarget(
    val moduleName: String,
    val abilityName: String,
)

private const val HARMONY_BROWSER_BUNDLE = "com.huawei.hmos.browser"
private const val HARMONY_BROWSER_MODULE = "entry"
private const val HARMONY_BROWSER_ABILITY = "MainAbility"

private const val HARMONY_KEYCODE_MEDIA_PLAY_PAUSE = 10
private const val HARMONY_KEYCODE_MEDIA_STOP = 11
private const val HARMONY_KEYCODE_MEDIA_NEXT = 12
private const val HARMONY_KEYCODE_MEDIA_PREVIOUS = 13
private const val HARMONY_KEYCODE_MEDIA_REWIND = 14
private const val HARMONY_KEYCODE_MEDIA_FAST_FORWARD = 15
private const val HARMONY_KEYCODE_VOLUME_UP = 16
private const val HARMONY_KEYCODE_VOLUME_DOWN = 17
private const val HARMONY_KEYCODE_DPAD_UP = 2012
private const val HARMONY_KEYCODE_DPAD_DOWN = 2013
private const val HARMONY_KEYCODE_DPAD_LEFT = 2014
private const val HARMONY_KEYCODE_DPAD_RIGHT = 2015
private const val HARMONY_KEYCODE_DPAD_CENTER = 2016
private const val HARMONY_KEYCODE_TAB = 2049
private const val HARMONY_KEYCODE_ENTER = 2054
private const val HARMONY_KEYCODE_DEL = 2055
private const val HARMONY_KEYCODE_MENU = 2067
private const val HARMONY_KEYCODE_ESCAPE = 2070
private const val HARMONY_KEYCODE_BUTTON_A = 2301
private const val HARMONY_KEYCODE_BUTTON_B = 2302
private const val HARMONY_KEYCODE_TV = 2672
private const val HARMONY_KEYCODE_TV2 = 2673
private const val HARMONY_KEYCODE_VIDEO = 2683

@JsonIgnoreProperties(ignoreUnknown = true)
private data class HarmonyLayoutNode(
    val attributes: Map<String, String> = emptyMap(),
    val children: List<HarmonyLayoutNode> = emptyList(),
) {

    fun toTreeNode(): TreeNode {
        val mappedAttributes = mutableMapOf<String, String>()

        attributes["bounds"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["bounds"] = it }
        attributes["text"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["text"] = it }
            ?: attributes["originalText"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["text"] = it }
        attributes["hint"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["hintText"] = it }
        attributes["description"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["accessibilityText"] = it }
        attributes["id"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["resource-id"] = it }
            ?: attributes["key"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["resource-id"] = it }
            ?: attributes["accessibilityId"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["resource-id"] = it }
        attributes["type"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["class"] = it }
        attributes["bundleName"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["bundleName"] = it }
        attributes["abilityName"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["abilityName"] = it }
        attributes["visible"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["visible"] = it }
        attributes["scrollable"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["scrollable"] = it }
        attributes["clickable"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["clickable"] = it }
        attributes["enabled"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["enabled"] = it }
        attributes["focused"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["focused"] = it }
        attributes["checked"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["checked"] = it }
        attributes["selected"]?.takeIf { it.isNotBlank() }?.let { mappedAttributes["selected"] = it }

        return TreeNode(
            attributes = mappedAttributes,
            children = children.map { it.toTreeNode() },
            clickable = attributes["clickable"].toBooleanOrNull(),
            enabled = attributes["enabled"].toBooleanOrNull(),
            focused = attributes["focused"].toBooleanOrNull(),
            checked = attributes["checked"].toBooleanOrNull(),
            selected = attributes["selected"].toBooleanOrNull(),
        )
    }

    private fun String?.toBooleanOrNull(): Boolean? {
        return when (this?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }
}
