package io.github.yuroyami.kiteplayer.output

import android.app.Activity
import android.graphics.PixelFormat
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.util.concurrent.CountDownLatch

/**
 * The one SurfaceView host of the renderer device test. Test-private: it is not
 * a reusable view and never becomes one; the view module owns the reusable phone host. The latch hands the
 * created Surface to the test thread; destruction is driven by the test removing the view.
 */
internal class RendererTestActivity : Activity() {

    lateinit var surfaceView: SurfaceView
        private set

    val surfaceCreated = CountDownLatch(1)
    val surfaceDestroyed = CountDownLatch(1)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        surfaceView = SurfaceView(this)
        // What the renderer asks of its host: the default is RGB 565 (#1397).
        surfaceView.holder.setFormat(PixelFormat.RGBX_8888)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceCreated.countDown()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceDestroyed.countDown()
            }
        })
        setContentView(surfaceView)
    }
}
