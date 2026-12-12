package app.submarine.ui

import androidx.compose.ui.graphics.Color

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

internal class EmojiHistory(context: Context) {
    private val preferences = context.getSharedPreferences("emoji_history",Context.MODE_PRIVATE)
    private val counts = runCatching { JSONObject(preferences.getString("counts","{}")!!) }.getOrDefault(JSONObject())
    private val recent = runCatching { JSONArray(preferences.getString("recent","[]")!!).let { array -> (0 until array.length()).map { array.getString(it) } } }.getOrDefault(emptyList()).toMutableList()
    fun recent() = recent.toList()
    fun frequent() = counts.keys().asSequence().toList().sortedWith(compareByDescending<String> { counts.optInt(it) }.thenBy { recent.indexOf(it).let { index -> if(index < 0) Int.MAX_VALUE else index } }).take(14)
    fun used(emoji: String) {
        recent.remove(emoji); recent.add(0,emoji)
        while(recent.size > 32) recent.removeAt(recent.lastIndex)
        counts.put(emoji,(counts.optInt(emoji).toLong()+1).coerceAtMost(Int.MAX_VALUE.toLong()))
        preferences.edit().putString("counts",counts.toString()).putString("recent",JSONArray(recent).toString()).apply()
    }
}

private val emojiCategories = linkedMapOf(
    "😀 Смайлы" to "😀 😃 😄 😁 😆 😅 😂 🤣 🥲 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😗 😙 😚 😋 😛 😝 😜 🤪 🤨 🧐 🤓 😎 🥸 🤩 🥳 😏 😒 😞 😔 😟 😕 🙁 ☹️ 😣 😖 😫 😩 🥺 😢 😭 😤 😠 😡 🤬 🤯 😳 🥵 🥶 😱 😨 😰 😥 😓 🤗 🤔 🫣 🤭 🫢 🤫 🤥 😶 😐 😑 😬 🙄 😯 😦 😧 😮 😲 🥱 😴 🤤 😪 😵 🤐 🥴 🤢 🤮 🤧 😷 🤒 🤕 🤑 🤠 😈 👿 👻 💀 👽 🤖 💩",
    "👋 Жесты" to "👋 🤚 🖐️ ✋ 🖖 👌 🤌 🤏 ✌️ 🤞 🫰 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ 👍 👎 ✊ 👊 🤛 🤜 👏 🙌 👐 🤲 🤝 🙏 ✍️ 💅 🤳 💪 🦾 👀 👁️ 👂 👃 🧠 👶 👧 🧒 👦 👩 🧑 👨 👵 🧓 👴 🙋 🙆 🙅 🤷 🤦 💁 🙇 🧑‍💻 🧑‍🚀",
    "❤️ Символы" to "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❤️‍🔥 💕 💞 💓 💗 💖 💘 💝 💟 ❣️ 💯 💢 💥 💫 💦 💨 💤 🔥 ✨ ⭐ 🌟 ⚡ ✅ ☑️ ✔️ ❌ ❎ ❗ ❓ ⁉️ ⚠️ 🚫 ⛔ ♻️ 🔱 ⚜️ 🔔 🔕 🎵 🎶 💬 💭 🗯️ 🔴 🟠 🟡 🟢 🔵 🟣 ⚫ ⚪ 🟤 🔺 🔻 🔹 🔸",
    "🐱 Природа" to "🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🐦 🦆 🦉 🦇 🐺 🐴 🦄 🐝 🦋 🐌 🐞 🐢 🐍 🦎 🦖 🐙 🦑 🦐 🦀 🐠 🐟 🐡 🐬 🐳 🦈 🐊 🐘 🦒 🐕 🐈 🦔 🌵 🎄 🌲 🌳 🌴 🌱 🌿 🍀 🍁 🍂 🍃 🌺 🌸 🌼 🌻 🌹 🌷 🌍 🌙 ☀️ 🌤️ ☁️ 🌧️ ⛈️ 🌈 ❄️ ☃️ 🌊",
    "🍕 Еда" to "🍏 🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🫐 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🥑 🥦 🥕 🌽 🥔 🍞 🥐 🧀 🥚 🍳 🥞 🥓 🍗 🍖 🌭 🍔 🍟 🍕 🌮 🌯 🥙 🥗 🍝 🍜 🍲 🍣 🍤 🍚 🍨 🍦 🍰 🎂 🧁 🍫 🍬 🍭 🍯 🍼 🥛 ☕ 🍵 🧃 🥤 🧋 🍺 🍻 🍷 🥂 🍾",
    "🚀 Занятия" to "⚽ 🏀 🏈 ⚾ 🎾 🏐 🏓 🏸 🏒 🏹 🎣 🤿 🥊 ⛸️ 🎿 🛷 🏂 🏊 🚴 🏆 🥇 🎮 🎲 🧩 🎨 🎬 🎤 🎧 🎸 🎹 🎺 🥁 🚗 🚕 🚌 🚎 🏎️ 🚑 🚒 🚓 🚲 🛵 🏍️ 🚂 🚆 ✈️ 🚀 🛸 🚁 ⛵ 🚤 🛥️ 🚢 ⚓ 🗺️ 🏠 🏡 🏢 🏖️ 🏝️ ⛰️ 🗻 🏕️ 🎡 🎢",
    "💡 Предметы" to "⌚ 📱 💻 ⌨️ 🖥️ 🖨️ 🖱️ 💾 📷 📸 📹 🎥 📺 📻 🎙️ 🧭 ⏰ ⏳ 🔋 🔌 💡 🔦 🕯️ 🧯 🛢️ 💸 💵 💰 💎 🔧 🔨 🛠️ ⚙️ 🔩 🧲 🧪 🔬 🔭 💊 🩹 🛏️ 🛋️ 🚪 🪞 🧴 🧹 🧺 🧻 🧼 🪥 🎁 🎈 🎉 🎊 🪄 ✉️ 📦 📚 📖 📝 ✏️ 📎 📌 📍 🔒 🔑")

/** System glyphs are rasterized off the UI thread once, then reused during scrolling. */
internal object SystemEmojiCache {
    private val cache = object: android.util.LruCache<String,android.graphics.Bitmap>(8*1024*1024) {
        override fun sizeOf(key: String,value: android.graphics.Bitmap) = value.allocationByteCount
    }
    fun render(emoji: String,pixels: Int,foreground: Int): android.graphics.Bitmap {
        val key = "$pixels:$foreground:$emoji"
        cache.get(key)?.let { return it }
        val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = foreground; textSize = pixels.toFloat(); typeface = android.graphics.Typeface.DEFAULT }
        val metrics = paint.fontMetrics
        val side = ceil(maxOf(pixels*1.4f,paint.measureText(emoji),metrics.descent-metrics.ascent)).toInt().coerceIn(16,256)
        val bitmap = android.graphics.Bitmap.createBitmap(side,side,android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bitmap).drawText(emoji,(side-paint.measureText(emoji))/2f,(side-metrics.ascent-metrics.descent)/2f,paint)
        cache.put(key,bitmap)
        return bitmap
    }
}

@Composable fun EmojiPicker(modifier: Modifier = Modifier,repo:app.submarine.data.Repository?=null,onGif:((app.submarine.core.Attachment)->Unit)?=null,sharedPanel:Boolean=false,onPick: (String)->Boolean) {
    val context = LocalContext.current
    val history = remember { EmojiHistory(context) }
    var revision by remember { mutableIntStateOf(0) }
    var category by remember { mutableStateOf(emojiCategories.keys.first()) }
    val recent = remember(revision) { history.recent() }
    val frequent = remember(revision) { history.frequent() }
    var gifs by remember {mutableStateOf(false)}
    val categoryEmoji = remember(category) { emojiCategories.getValue(category).split(" ") }
    val glyphs = remember(categoryEmoji,recent,frequent) { (categoryEmoji+recent.take(14)+frequent).distinct() }
    val density = LocalDensity.current
    val glyphPixels = with(density) { 26.sp.toPx().toInt().coerceIn(16,128) }
    val glyphSize = with(density) { (glyphPixels*1.4f).toDp() }.coerceAtMost(40.dp)
    val glyphColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val rendered by produceState<Map<String,android.graphics.Bitmap>>(emptyMap(),glyphs,glyphPixels,glyphColor) {
        value = withContext(Dispatchers.Default) { glyphs.associateWith { SystemEmojiCache.render(it,glyphPixels,glyphColor) } }
    }
    val currentPick by rememberUpdatedState(onPick)
    val grid = rememberScrollState()
    LaunchedEffect(category) { grid.scrollTo(0) }
    val shape=if(sharedPanel) androidx.compose.ui.graphics.RectangleShape else RoundedCornerShape(topStart=22.dp,topEnd=22.dp)
    val emojiShape=RoundedCornerShape(14.dp)
    Surface(modifier=if(sharedPanel) modifier else modifier.cardBackdrop(22.dp),
        color=if(sharedPanel) Color.Transparent else frostedTint(MaterialTheme.colorScheme.surfaceContainer),shape=shape) {
        Column(Modifier.fillMaxSize()) {
            val categoryList=androidx.compose.foundation.lazy.rememberLazyListState()
            LazyRow(modifier=Modifier.fillMaxWidth().horizontalEdgeFade(categoryList),state=categoryList,
                contentPadding = PaddingValues(horizontal = 12.dp),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if(repo!=null) item { FilterChip(selected=gifs,onClick={gifs=!gifs},label={Text("GIF")}) }
                items(emojiCategories.keys.toList()) { label -> FilterChip(selected = !gifs && label == category,onClick = { gifs=false; category = label },label = { Text(label) }) }
            }
            androidx.compose.animation.Crossfade(gifs,modifier=Modifier.weight(1f),label="savedGifs") { show ->
            if(show && repo!=null) SavedGifGrid(repo,onGif) else BoxWithConstraints(Modifier.fillMaxSize()) {
                val columns = (maxWidth.value/42f).toInt().coerceAtLeast(1)
                // A category is bounded to about 110 glyphs. Compose its rows once;
                // scrolling then only moves the layer, without lazy cell subcomposition.
                Column(Modifier.fillMaxSize().scrollDecoration(grid,fadeEdges=false).verticalEdgeFade(grid).verticalScroll(grid).padding(8.dp)) {
                    @Composable fun section(title: String,values: List<String>) {
                        Text(title,Modifier.padding(8.dp),style = MaterialTheme.typography.labelLarge,color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val rows = remember(values,columns) { values.chunked(columns) }
                        rows.forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { emoji ->
                                    Box(Modifier.weight(1f).height(42.dp).clip(emojiShape)
                                        .clickable { if(currentPick(emoji)) { history.used(emoji); revision++ } },
                                        contentAlignment = Alignment.Center) {
                                        val bitmap = rendered[emoji]
                                        if(bitmap != null) Image(bitmap.asImageBitmap(),emoji,Modifier.size(glyphSize)) else EmojiGlyph(emoji)
                                    }
                                }
                                repeat(columns-row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                    section("Недавние",recent.take(14))
                    if(recent.isEmpty()) Text(stringResource(LocalizedStrings.ui_here_will_be_selected_emojis),Modifier.padding(8.dp),style = MaterialTheme.typography.bodySmall)
                    if(frequent.isNotEmpty()) section("Часто используемые",frequent)
                    section(category,categoryEmoji)
                }
            }
            }
        }
    }
}
