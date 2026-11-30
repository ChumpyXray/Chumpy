package slop.miho.chumpy.widget

import android.app.Application
import android.graphics.Bitmap
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import slop.miho.chumpy.core.TunnelState
import slop.miho.chumpy.ui.theme.orbWidgetColors
import java.io.File

/**
 * The picker preview's own darkroom: the same [WidgetRenderer] the launcher orb paints
 * with, run here over a stand-in session and developed into a PNG — the picture the
 * picker shows before the widget has ever drawn. Not a test that can fail; a tool the
 * resource is regenerated through:
 *
 *     ./gradlew testDebugUnitTest --tests '*WidgetPreviewShot*'
 *
 * The print lands in `build/preview/` (or wherever `-Dpreview.out=` says), and is then
 * shelved into `res/drawable-nodpi` as the provider's `previewImage` by hand — the
 * preview is a committed resource, not a build product, so a build never rewrites the
 * repo underneath the developer.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class WidgetPreviewShot {

    /** The print's size: generous, so the picker scales it down instead of up. */
    private val size = 600

    @Test
    fun `develop the picker preview`() {
        val context = RuntimeEnvironment.getApplication()
        val bitmap = WidgetRenderer.render(
            context = context,
            width = size,
            height = size,
            // The preview wears the widget's most telling face: the tunnel up — the
            // button in the accent — a region named, a subscription riding the rim,
            // and the pin row three circles deep with its pick told apart by fill.
            state = TunnelState.UP,
            face = WidgetFace(
                flag = "🇩🇪",
                region = "Frankfurt",
                subscription = "Chumpy",
            ),
            pins = listOf(
                WidgetPin("frankfurt", "🇩🇪", "Frankfurt", active = true),
                WidgetPin("amsterdam", "🇳🇱", "Amsterdam", active = false),
                WidgetPin("helsinki", "🇫🇮", "Helsinki", active = false),
            ),
            colors = orbWidgetColors(context, darkTheme = true),
        )
        val out = File(System.getProperty("preview.out") ?: "build/preview/widget_orb_preview.png")
        out.parentFile?.mkdirs()
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
