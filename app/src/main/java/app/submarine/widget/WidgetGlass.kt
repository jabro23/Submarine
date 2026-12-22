package app.submarine.widget

import android.graphics.*
import android.util.LruCache
import android.util.SizeF

internal fun widgetArtworkResource(artwork:WidgetArtwork,weather:WidgetWeatherIcon?,period:WeatherDayPart=WeatherDayPart.DAY):Int=when(artwork) {
    WidgetArtwork.NONE -> 0
    WidgetArtwork.OCEAN -> app.submarine.R.drawable.ocean_wallpaper_landscape
    WidgetArtwork.WEATHER -> when(period) {
        WeatherDayPart.DAWN -> when(weather) {
            WidgetWeatherIcon.SUN,WidgetWeatherIcon.MOON -> app.submarine.R.drawable.widget_scene_dawn_sun
            WidgetWeatherIcon.PARTLY,WidgetWeatherIcon.PARTLY_NIGHT -> app.submarine.R.drawable.widget_scene_dawn_partly
            WidgetWeatherIcon.CLOUD,null -> app.submarine.R.drawable.widget_scene_dawn_cloud
            WidgetWeatherIcon.RAIN -> app.submarine.R.drawable.widget_scene_dawn_rain
            WidgetWeatherIcon.SNOW -> app.submarine.R.drawable.widget_scene_dawn_snow
            WidgetWeatherIcon.FOG -> app.submarine.R.drawable.widget_scene_dawn_fog
            WidgetWeatherIcon.STORM -> app.submarine.R.drawable.widget_scene_dawn_storm
        }
        WeatherDayPart.DAY -> when(weather) {
            WidgetWeatherIcon.SUN -> app.submarine.R.drawable.widget_scene_sun
            WidgetWeatherIcon.PARTLY,WidgetWeatherIcon.PARTLY_NIGHT -> app.submarine.R.drawable.widget_scene_partly
            WidgetWeatherIcon.CLOUD,null -> app.submarine.R.drawable.widget_scene_cloud
            WidgetWeatherIcon.RAIN -> app.submarine.R.drawable.widget_scene_rain
            WidgetWeatherIcon.SNOW -> app.submarine.R.drawable.widget_scene_snow
            WidgetWeatherIcon.FOG -> app.submarine.R.drawable.widget_scene_fog
            WidgetWeatherIcon.STORM -> app.submarine.R.drawable.widget_scene_storm
            WidgetWeatherIcon.MOON -> app.submarine.R.drawable.widget_scene_moon
        }
        WeatherDayPart.DUSK -> when(weather) {
            WidgetWeatherIcon.SUN,WidgetWeatherIcon.MOON -> app.submarine.R.drawable.widget_scene_dusk_sun
            WidgetWeatherIcon.PARTLY,WidgetWeatherIcon.PARTLY_NIGHT -> app.submarine.R.drawable.widget_scene_dusk_partly
            WidgetWeatherIcon.CLOUD,null -> app.submarine.R.drawable.widget_scene_dusk_cloud
            WidgetWeatherIcon.RAIN -> app.submarine.R.drawable.widget_scene_dusk_rain
            WidgetWeatherIcon.SNOW -> app.submarine.R.drawable.widget_scene_dusk_snow
            WidgetWeatherIcon.FOG -> app.submarine.R.drawable.widget_scene_dusk_fog
            WidgetWeatherIcon.STORM -> app.submarine.R.drawable.widget_scene_dusk_storm
        }
        WeatherDayPart.NIGHT -> when(weather) {
            WidgetWeatherIcon.SUN,WidgetWeatherIcon.MOON -> app.submarine.R.drawable.widget_scene_night_sun
            WidgetWeatherIcon.PARTLY,WidgetWeatherIcon.PARTLY_NIGHT -> app.submarine.R.drawable.widget_scene_night_partly
            WidgetWeatherIcon.CLOUD,null -> app.submarine.R.drawable.widget_scene_night_cloud
            WidgetWeatherIcon.RAIN -> app.submarine.R.drawable.widget_scene_night_rain
            WidgetWeatherIcon.SNOW -> app.submarine.R.drawable.widget_scene_night_snow
            WidgetWeatherIcon.FOG -> app.submarine.R.drawable.widget_scene_night_fog
            WidgetWeatherIcon.STORM -> app.submarine.R.drawable.widget_scene_night_storm
        }
    }
}

internal object WidgetGlass {
    const val WEATHER_FRAME_COUNT=48
    private val weatherFrames=object:LruCache<String,Bitmap>(6*1024*1024) {
        override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount
    }

    fun hasWeatherEffect(weather:WidgetWeatherIcon?)=weather!=null

    @Synchronized fun weatherEffect(weather:WidgetWeatherIcon,frame:Int,width:Int,height:Int,light:Boolean,maxSide:Int=144,
        dayPart:WeatherDayPart=WeatherDayPart.DAY):Bitmap {
        val key="$weather/$frame/$width/$height/$light/$maxSide/$dayPart"
        weatherFrames.get(key)?.let { return it }
        // Keep the entire animation within the launcher's RemoteViews bitmap budget.
        val scale=maxSide.toFloat()/maxOf(width,height).coerceAtLeast(1)
        val w=(width*scale).toInt().coerceAtLeast(2)
        val h=(height*scale).toInt().coerceAtLeast(2)
        val image=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        val r=(20f*scale).coerceAtMost(minOf(w,h)/2f)
        canvas.clipPath(Path().apply { addRoundRect(RectF(1f,1f,w-1f,h-1f),r,r,Path.Direction.CW) })
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        val phase=frame.mod(WEATHER_FRAME_COUNT).toFloat()/WEATHER_FRAME_COUNT
        val random=kotlin.random.Random(91)
        fun wrap(value:Float,period:Float)=(value%period+period)%period
        when(weather) {
            WidgetWeatherIcon.RAIN,WidgetWeatherIcon.STORM,WidgetWeatherIcon.SNOW -> {
                val snow=weather==WidgetWeatherIcon.SNOW
                val storm=weather==WidgetWeatherIcon.STORM
                val slope=if(storm) .34f else .18f
                repeat(if(snow) 46 else if(storm) 64 else 26) {
                    val depth=random.nextFloat()
                    val originalX=random.nextFloat()*w
                    val originalY=random.nextFloat()*(h+28)
                    val phaseOffset=random.nextFloat()*2*Math.PI
                    val cycle=if(snow) { if(depth>.72f) 2 else 1 } else if(storm) 4+(depth*3).toInt() else 2+(depth*2).toInt()
                    val y=wrap(originalY+phase*(h+28)*cycle,h+28f)-14f
                    val drift=if(snow) {
                        val wind=kotlin.math.sin(phase*2*Math.PI+phaseOffset).toFloat()*(2f+depth*4f)
                        val flutter=kotlin.math.sin(phase*4*Math.PI+phaseOffset*2).toFloat()*1.4f
                        -(y+14f)*.10f+wind+flutter
                    } else -(y+14f)*slope
                    val x=wrap(originalX+drift,w.toFloat())
                    val alpha=(if(snow) 95+depth*115 else if(storm) 75+depth*110 else 45+depth*80).toInt()
                    val color=if(light) Color.argb(alpha,80,113,139) else Color.argb(alpha,222,239,252)
                    if(snow) {
                        val radius=.55f+depth*1.5f
                        paint.shader=RadialGradient(x,y,radius*1.45f,
                            intArrayOf(color,color,Color.TRANSPARENT),floatArrayOf(0f,.45f,1f),Shader.TileMode.CLAMP)
                        canvas.drawCircle(x,y,radius*1.45f,paint)
                    } else {
                        val length=if(storm) 8f+depth*12f else 4f+depth*8f
                        val tailX=x+length*slope
                        val tailY=y-length
                        paint.strokeWidth=.45f+depth*.55f
                        paint.shader=LinearGradient(tailX,tailY,x,y,
                            Color.TRANSPARENT,color,Shader.TileMode.CLAMP)
                        canvas.drawLine(tailX,tailY,x,y,paint)
                    }
                }
                paint.shader=null
            }
            WidgetWeatherIcon.FOG,WidgetWeatherIcon.CLOUD,WidgetWeatherIcon.PARTLY,WidgetWeatherIcon.PARTLY_NIGHT -> {
                val fog=weather==WidgetWeatherIcon.FOG
                // Several long, overlapping banks with constant density, drifting
                // at different rates. Nothing fades the whole widget in or out.
                repeat(if(fog) 6 else 4) { index ->
                    val depth=random.nextFloat()
                    val seed=random.nextFloat()*2*Math.PI
                    val motion=kotlin.math.sin(phase*2*Math.PI+seed).toFloat()
                    val x=wrap(w*(index*.37f+motion*(.08f+depth*.15f)),w.toFloat())
                    val y=h*(if(fog) .24f+index*.13f else .10f+index*.15f)
                    val radius=w*(if(fog) .55f+depth*.50f else .30f+depth*.28f)
                    val alpha=(if(fog) 55+depth*72 else 16+depth*32).toInt()
                    val color=if(light) Color.argb(alpha,133,158,174)
                        else Color.argb(alpha,207,227,239)
                    for(offset in listOf(-w,0,w)) {
                        canvas.save()
                        canvas.translate(x+offset,y+motion*h*.018f)
                        canvas.scale(1f,(h.toFloat()/w)*(if(fog) .19f+depth*.13f else .27f))
                        paint.shader=RadialGradient(0f,0f,radius.coerceAtLeast(1f),
                            intArrayOf(color,color,Color.TRANSPARENT),floatArrayOf(0f,.25f,1f),Shader.TileMode.CLAMP)
                        canvas.drawCircle(0f,0f,radius,paint)
                        canvas.restore()
                    }
                }
                paint.shader=null
            }
            WidgetWeatherIcon.SUN,WidgetWeatherIcon.MOON -> {
                // A local, diffuse halo around the light source. No artificial
                // horizontal streaks or changes to the overall scene brightness.
                val moon=weather==WidgetWeatherIcon.MOON
                val twilight=dayPart==WeatherDayPart.DAWN || dayPart==WeatherDayPart.DUSK
                val angle=phase*2*Math.PI
                val x=w*.83f+kotlin.math.sin(angle).toFloat()*w*.012f
                val y=h*(if(twilight) .66f else .18f)+kotlin.math.cos(angle).toFloat()*h*.012f
                val radius=maxOf(2f,minOf(w,h)*(.33f+.025f*kotlin.math.sin(angle).toFloat()))
                val color=if(moon) Color.argb(38,185,217,255) else
                    Color.argb(if(light) 42 else 56,255,231,173)
                paint.shader=RadialGradient(x,y,radius,
                    intArrayOf(color,Color.argb(Color.alpha(color)/2,Color.red(color),Color.green(color),Color.blue(color)),Color.TRANSPARENT),
                    floatArrayOf(0f,.26f,1f),Shader.TileMode.CLAMP)
                canvas.drawCircle(x,y,radius,paint)
                paint.shader=null
            }
        }
        weatherFrames.put(key,image)
        return image
    }
    private val backgrounds=LruCache<String,Bitmap>(8)

    @Synchronized fun background(light:Boolean,glass:Boolean,transparency:Int,softness:Int,aspect:Float?=null,
        cardSize:SizeF?=null,context:android.content.Context?=null,artwork:Int=0,accent:Int?=null):Bitmap {
        val key="$light/$glass/$transparency/$softness/$aspect/$cardSize/$artwork/$accent"
        backgrounds.get(key)?.let { return it }
        val width=cardSize?.width ?: 480f
        val height=cardSize?.height ?: 240f
        val scale=if(cardSize==null) 1f else 480f/maxOf(width,height)
        val image=Bitmap.createBitmap(kotlin.math.ceil(width*scale).toInt().coerceAtLeast(1),
            kotlin.math.ceil(height*scale).toInt().coerceAtLeast(1),Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        canvas.scale(image.width/width,image.height/height)
        val inset=if(cardSize==null) 1f else .65f.coerceAtMost(minOf(width,height)/4)
        val bounds=RectF(inset,inset,width-inset,height-inset)
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        val ry=cardSize?.let { 20f.coerceAtMost(minOf(bounds.width(),bounds.height())/2) }
            ?: if(aspect==null) 31f else bounds.height()/2
        val rx=aspect?.let { (ry*2/it).coerceAtMost(bounds.width()/2) } ?: ry
        val corners=Path().apply { addRoundRect(bounds,rx,ry,Path.Direction.CW) }
        canvas.clipPath(corners)
        val alpha=255*(100-transparency.coerceIn(0,100))/100
        paint.color=if(light) Color.argb(alpha,232,248,247) else Color.argb(alpha,18,40,52)
        canvas.drawRect(bounds,paint)
        if(artwork!=0 && context!=null) {
            BitmapFactory.decodeResource(context.resources,artwork)?.let { scene ->
                val zoom=maxOf(bounds.width()/scene.width,bounds.height()/scene.height)
                val w=scene.width*zoom
                val h=scene.height*zoom
                paint.alpha=alpha
                paint.isFilterBitmap=true
                val clearScene=artwork in setOf(app.submarine.R.drawable.widget_scene_sun,
                    app.submarine.R.drawable.widget_scene_partly,app.submarine.R.drawable.widget_scene_moon,
                    app.submarine.R.drawable.widget_scene_dawn_sun,app.submarine.R.drawable.widget_scene_dawn_partly,
                    app.submarine.R.drawable.widget_scene_dusk_sun,app.submarine.R.drawable.widget_scene_dusk_partly,
                    app.submarine.R.drawable.widget_scene_night_sun,app.submarine.R.drawable.widget_scene_night_partly)
                val twilight=artwork in setOf(app.submarine.R.drawable.widget_scene_dawn_sun,app.submarine.R.drawable.widget_scene_dawn_partly,
                    app.submarine.R.drawable.widget_scene_dusk_sun,app.submarine.R.drawable.widget_scene_dusk_partly)
                val top=if(clearScene && h>bounds.height()) bounds.top-(h-bounds.height())*(if(twilight) .66f else .12f)
                    else bounds.centerY()-h/2
                canvas.drawBitmap(scene,null,RectF(bounds.centerX()-w/2,top,bounds.centerX()+w/2,top+h),paint)
                scene.recycle()
                paint.color=if(light) Color.argb(if(clearScene) 160 else 196,240,248,251)
                    else Color.argb(if(clearScene) 138 else 155,8,18,29)
                canvas.drawRect(bounds,paint)
                if(accent!=null) {
                    paint.color=(accent and 0x00ffffff) or 0x18000000
                    canvas.drawRect(bounds,paint)
                }
            }
        }
        if(glass && alpha>0) {
            val shine=(alpha/90f).coerceAtMost(1f)
            val radius=if(cardSize==null) 95f+softness.coerceIn(0,100)*2.8f
                else 42f+softness.coerceIn(0,100)*1.25f
            paint.shader=RadialGradient(if(cardSize==null) 35f else 16f,if(cardSize==null) -12f else -5f,radius,
                if(light) 0xcaffffff.toInt() else accent?.let { (it and 0x00ffffff) or 0x65000000 } ?: 0x8065bdc8.toInt(),Color.TRANSPARENT,Shader.TileMode.CLAMP)
            paint.alpha=(255*shine).toInt()
            canvas.drawRect(bounds,paint)
            paint.shader=RadialGradient(width-(if(cardSize==null) 20f else 9f),height+1f,radius*.7f,
                if(light) 0x585dcacb else 0x467c9ef9,Color.TRANSPARENT,Shader.TileMode.CLAMP)
            canvas.drawRect(bounds,paint)
            paint.shader=LinearGradient(0f,0f,0f,height+5f,
                intArrayOf(0xbbffffff.toInt(),0x25ffffff,0x555be2dc),null,Shader.TileMode.CLAMP)
            paint.style=Paint.Style.STROKE
            paint.strokeWidth=if(cardSize==null) 3f else 1.3f
            canvas.drawRoundRect(bounds,rx,ry,paint)
        }
        backgrounds.put(key,image)
        return image
    }
}
