package slop.miho.chumpy.ui

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import slop.miho.chumpy.ChumpyApp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = ChumpyApp::class)
class MainViewModelInitTest {
    @Test
    fun `MainViewModel initializes cleanly on main thread with Dispatchers Main immediate`() {
        val app = RuntimeEnvironment.getApplication()
        val store = ViewModelStore()
        try {
            val vm = ViewModelProvider(
                store,
                ViewModelProvider.AndroidViewModelFactory.getInstance(app),
            )[MainViewModel::class.java]
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(vm.home.value)
            assertNotNull(vm.servers.value)
            assertNotNull(vm.stats.value)
            vm.setAppInForeground(false)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            vm.setAppInForeground(true)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        } finally {
            store.clear()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
