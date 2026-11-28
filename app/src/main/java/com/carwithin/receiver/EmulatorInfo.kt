package com.carwithin.receiver

import android.content.Context
import android.os.Build

/**
 * 判断是不是跑在 Android 模拟器里。
 *
 * 用途只有一个：模拟器没有硬件视频解码器（全是 c2.android.* 软件解码），
 * 720p 的 H.265 在 x86 上大概只能跑 10fps 上下，而且 GPU 也是软件模拟的。
 * 这种情况改用 SurfaceView 绕开 Compose 合成，能明显快一截。
 */
object EmulatorInfo {

    fun isEmulator(@Suppress("UNUSED_PARAMETER") context: Context? = null): Boolean {
        val fingerprint = Build.FINGERPRINT ?: ""
        val model = Build.MODEL ?: ""
        val product = Build.PRODUCT ?: ""
        val hardware = Build.HARDWARE ?: ""
        val brand = Build.BRAND ?: ""
        val device = Build.DEVICE ?: ""

        if (fingerprint.startsWith("generic")) return true
        if (fingerprint.contains("emulator", ignoreCase = true)) return true
        if (fingerprint.contains("vbox", ignoreCase = true)) return true

        if (model.contains("google_sdk", ignoreCase = true)) return true
        if (model.contains("Emulator", ignoreCase = true)) return true
        if (model.contains("Android SDK built for", ignoreCase = true)) return true

        if (product.contains("sdk", ignoreCase = true)) return true
        if (product.contains("emulator", ignoreCase = true)) return true
        if (product.contains("simulator", ignoreCase = true)) return true
        if (product.contains("vbox", ignoreCase = true)) return true

        if (hardware.contains("goldfish", ignoreCase = true)) return true
        if (hardware.contains("ranchu", ignoreCase = true)) return true
        if (hardware.contains("vbox", ignoreCase = true)) return true

        return brand.startsWith("generic") && device.startsWith("generic")
    }
}
