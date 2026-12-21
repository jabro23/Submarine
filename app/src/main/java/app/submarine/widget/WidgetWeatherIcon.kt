package app.submarine.widget

import app.submarine.R
import kotlinx.serialization.Serializable

@Serializable
internal enum class WidgetWeatherIcon(val drawable:Int,val description:String,val lightTint:Int,val darkTint:Int) {
    SUN(R.drawable.weather_widget_sun,"Ясно, день",0xff8a4c00.toInt(),0xffffc969.toInt()),
    MOON(R.drawable.weather_widget_moon,"Ясно, ночь",0xff424777.toInt(),0xffd0d7ff.toInt()),
    PARTLY(R.drawable.weather_widget_partly,"Переменная облачность",0xff795100.toInt(),0xffffd990.toInt()),
    PARTLY_NIGHT(R.drawable.weather_widget_partly_night,"Переменная облачность",0xff424777.toInt(),0xffd0d7ff.toInt()),
    CLOUD(R.drawable.weather_widget_cloud,"Пасмурно",0xff425a6a.toInt(),0xffc7dce8.toInt()),
    FOG(R.drawable.weather_widget_fog,"Туман",0xff425a6a.toInt(),0xffc7dce8.toInt()),
    RAIN(R.drawable.weather_widget_rain,"Дождь",0xff14597f.toInt(),0xff9bdbff.toInt()),
    SNOW(R.drawable.weather_widget_snow,"Снег",0xff165877.toInt(),0xffbaeaff.toInt()),
    STORM(R.drawable.weather_widget_storm,"Гроза",0xff6a467c.toInt(),0xffe6c6ff.toInt())
}

internal fun widgetWeatherIcon(code:Int?,daylight:Boolean=true):WidgetWeatherIcon? = when(code) {
    0 -> if(daylight) WidgetWeatherIcon.SUN else WidgetWeatherIcon.MOON
    1,2 -> if(daylight) WidgetWeatherIcon.PARTLY else WidgetWeatherIcon.PARTLY_NIGHT
    3 -> WidgetWeatherIcon.CLOUD
    45,48 -> WidgetWeatherIcon.FOG
    51,53,55,56,57,61,63,65,66,67,80,81,82 -> WidgetWeatherIcon.RAIN
    71,73,75,77,85,86 -> WidgetWeatherIcon.SNOW
    95,96,99 -> WidgetWeatherIcon.STORM
    else -> null
}
