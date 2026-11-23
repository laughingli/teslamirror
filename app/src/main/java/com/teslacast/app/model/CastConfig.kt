package com.teslacast.app.model

data class CastConfig(
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Int = 0,
    val fps: Int = 0,
    val enableVpn: Boolean = true,
    val enableRemoteControl: Boolean = true,
    val castMode: CastMode = CastMode.FULL_SCREEN,
    val targetAppPackage: String? = null,
    val audioEnabled: Boolean = false,
    val jpegQuality: Int = 80
) : java.io.Serializable

enum class CastMode {
    FULL_SCREEN,
    SINGLE_APP
}

enum class CastStatus {
    IDLE,
    PREPARING,
    CASTING,
    ERROR
}

data class TouchEvent(
    val type: TouchType,
    val x: Float,
    val y: Float,
    val pointerId: Int = 0
)

enum class TouchType {
    DOWN,
    MOVE,
    UP
}
