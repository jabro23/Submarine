package app.submarine.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.submarine.R
import app.submarine.core.*

@Composable internal fun ChatShortcut.settingLabel(): String = stringResource(when(this) {
    ChatShortcut.CALL -> R.string.option_chatshortcut_call
    ChatShortcut.VIDEO -> R.string.option_chatshortcut_video
    ChatShortcut.PIN -> R.string.option_chatshortcut_pin
    ChatShortcut.FAVORITES -> R.string.option_chatshortcut_favorites
    ChatShortcut.ATTACH -> R.string.option_chatshortcut_attach
})

@Composable internal fun HolidayMode.settingLabel(): String = stringResource(when(this) {
    HolidayMode.AUTO -> R.string.option_holidaymode_auto
    HolidayMode.CUSTOM -> R.string.option_holidaymode_custom
    HolidayMode.OFF -> R.string.option_holidaymode_off
})

@Composable internal fun GarlandStyle.settingLabel(): String = stringResource(when(this) {
    GarlandStyle.WARM -> R.string.option_garlandstyle_warm
    GarlandStyle.COLOR -> R.string.option_garlandstyle_color
    GarlandStyle.ICE -> R.string.option_garlandstyle_ice
})

@Composable internal fun GarlandMotion.settingLabel(): String = stringResource(when(this) {
    GarlandMotion.STEADY -> R.string.option_garlandmotion_steady
    GarlandMotion.GLOW -> R.string.option_garlandmotion_glow
    GarlandMotion.WAVE -> R.string.option_garlandmotion_wave
})

@Composable internal fun VideoPortholeStyle.settingLabel(): String = stringResource(when(this) {
    VideoPortholeStyle.THIN -> R.string.option_videoportholestyle_thin
    VideoPortholeStyle.DOUBLE -> R.string.option_videoportholestyle_double
    VideoPortholeStyle.MATTE -> R.string.option_videoportholestyle_matte
})

@Composable internal fun CircleBubbles.settingLabel(): String = stringResource(when(this) {
    CircleBubbles.AUDIO -> R.string.option_circlebubbles_audio
    CircleBubbles.SUBTLE -> R.string.option_circlebubbles_subtle
    CircleBubbles.OFF -> R.string.option_circlebubbles_off
})
