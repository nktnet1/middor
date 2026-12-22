package org.nktnet.middor.services

import android.graphics.SurfaceTexture
import android.view.TextureView

// The nullable getter and non-null setter make surfaceTexture a read-only Kotlin property.
@Suppress("UsePropertyAccessSyntax")
internal fun TextureView.setSurfaceTextureForTest(texture: SurfaceTexture) {
    setSurfaceTexture(texture)
}
