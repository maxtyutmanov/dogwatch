package dogwatch.dev

import dogwatch.core.camera.CameraCapabilities
import dogwatch.core.camera.CameraConfig
import dogwatch.core.camera.CameraDriver
import dogwatch.core.camera.JpegFrame
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.abs
import kotlin.math.sin

/**
 * Fake camera for the dev server: a moving test pattern showing the lens, profile, rotation and a
 * clock, so the whole streaming path can be exercised without a phone.
 */
class TestPatternCamera : CameraDriver {
    private val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "test-pattern").apply { isDaemon = true } }
    private var task: ScheduledFuture<*>? = null
    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm:ss.S")

    override fun unavailableReason(): String? = null

    override fun capabilities() = CameraCapabilities(lenses = listOf("back", "front"), torchLenses = setOf("back"))

    @Synchronized
    override fun start(config: CameraConfig, listener: CameraDriver.Listener) {
        task?.cancel(false)
        var n = 0
        val startDelay = 400L // like a real camera, the first frame takes a moment
        task = executor.scheduleAtFixedRate(
            { listener.onFrame(render(config, n++)) },
            startDelay,
            1000L / config.profile.fps,
            TimeUnit.MILLISECONDS,
        )
    }

    @Synchronized
    override fun stop() {
        task?.cancel(false)
        task = null
    }

    private fun render(config: CameraConfig, n: Int): JpegFrame {
        val p = config.profile
        // Sensor image is landscape; extra rotation turns it like the real driver would.
        val sideways = config.rotation % 180 != 0
        val w = if (sideways) p.height else p.width
        val h = if (sideways) p.width else p.height
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

        val base = if (config.torch) Color(250, 240, 215) else if (config.lens == "front") Color(40, 52, 70) else Color(58, 46, 36)
        g.color = base
        g.fillRect(0, 0, w, h)
        // Floor line and a bouncing "dog".
        g.color = base.darker()
        g.fillRect(0, h * 3 / 4, w, h / 4)
        val t = n / p.fps.toDouble()
        val x = (abs(((t * 0.25) % 2.0) - 1.0) * (w - 80)).toInt() + 40
        val y = (h * 3 / 4 - 30 - abs(sin(t * 3)) * h / 6).toInt()
        g.color = Color(0xB5, 0x65, 0x2B)
        g.fillOval(x - 30, y - 30, 60, 60)
        g.stroke = BasicStroke(3f)
        g.color = Color.WHITE
        g.drawOval(x - 30, y - 30, 60, 60)

        val fg = if (config.torch) Color.DARK_GRAY else Color.WHITE
        g.color = fg
        g.font = Font(Font.SANS_SERIF, Font.BOLD, (h / 14).coerceAtLeast(14))
        g.drawString(LocalTime.now().format(clockFormat), 16, h / 10)
        g.font = Font(Font.SANS_SERIF, Font.PLAIN, (h / 24).coerceAtLeast(11))
        g.drawString("TEST PATTERN · ${config.lens} · ${p.id} ${p.width}×${p.height} · rot ${config.rotation}°", 16, h / 10 + h / 18)
        // An arrow that should point up when the rotation is right.
        g.stroke = BasicStroke(4f)
        g.drawLine(w - 40, h / 4, w - 40, 40)
        g.drawLine(w - 40, 40, w - 52, 56)
        g.drawLine(w - 40, 40, w - 28, 56)
        g.dispose()

        return JpegFrame(encode(img, p.jpegQuality / 100f), w, h)
    }

    private fun encode(img: BufferedImage, quality: Float): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { ios ->
            writer.output = ios
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality
            }
            writer.write(null, IIOImage(img, null, null), param)
        }
        writer.dispose()
        return out.toByteArray()
    }
}
