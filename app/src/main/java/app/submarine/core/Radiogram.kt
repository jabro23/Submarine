package app.submarine.core

import java.text.Normalizer
import java.util.Locale

// Versioned discriminator in the existing signed text field. Older clients display the text.
internal const val RADIOGRAM_PREFIX="\u2063\u200B\u200C\u2063"
internal fun radiogramText(wire:String):String? =
    wire.takeIf { it.startsWith(RADIOGRAM_PREFIX) }?.removePrefix(RADIOGRAM_PREFIX)?.takeIf(String::isNotBlank)
internal fun radiogramPreview(text:String):String = if(radiogramText(text)!=null) "Радиограмма" else text

internal data class MorsePulse(val start:Int,val end:Int)
internal data class MorseLetter(val start:Int,val end:Int,val textEnd:Int,val code:String,val textStart:Int)

internal class MorseTimeline private constructor(val text:String,val pulses:List<MorsePulse>,val letters:List<MorseLetter>,val duration:Int) {
    fun lastLetterAt(position:Int):MorseLetter? {
        val index=letters.binarySearchBy(position) { it.end }
        return letters.getOrNull(if(index>=0) index else -index-2)
    }

    fun letterAt(position:Int):MorseLetter? {
        val index=letters.binarySearchBy(position) { it.start }
        return letters.getOrNull(if(index>=0) index else -index-2)?.takeIf { position<it.end }
    }

    fun pulseAt(position:Int):MorsePulse? {
        val index=pulses.binarySearchBy(position) { it.start }
        return pulses.getOrNull(if(index>=0) index else -index-2)?.takeIf { position<it.end }
    }

    companion object {
        private val alphabet=buildMap<Char,String> {
            fun add(chars:String,codes:String) { putAll(chars.asIterable().zip(codes.split(' '))) }
            add("ABCDEFGHIJKLMNOPQRSTUVWXYZ",".- -... -.-. -.. . ..-. --. .... .. .--- -.- .-.. -- -. --- .--. --.- .-. ... - ..- ...- .-- -..- -.-- --..")
            add("АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ",".- -... .-- --. -.. . . ...- --.. .. .--- -.- .-.. -- -. --- .--. .-. ... - ..- ..-. .... -.-. ---. ---- --.- --.-- -.-- -..- ..-.. ..-- .-.-")
            add("0123456789","----- .---- ..--- ...-- ....- ..... -.... --... ---.. ----.")
            add(".,?!:;-/()'\u0022=@+","...... .-.-.- ..--.. -.-.-- ---... -.-.-. -....- -..-. -.--. -.--.- .----. .-..-. -...- .--.-. .-.-.")
        }
        private val grapheme=Regex("\\X")

        fun encode(text:String):MorseTimeline {
            val pulses=mutableListOf<MorsePulse>()
            val letters=mutableListOf<MorseLetter>()
            var time=0
            var wordBreak=false
            var nearestLetter=text.firstOrNull(Char::isLetter)
            for(match in grapheme.findAll(text)) {
                if(match.value.all(Char::isWhitespace)) {
                    if(letters.isNotEmpty()) wordBreak=true
                    continue
                }
                if(letters.isNotEmpty()) time+=if(wordBreak) 560 else 240
                wordBreak=false
                val normalized=Normalizer.normalize(match.value,Normalizer.Form.NFC)
                val code=normalized.uppercase(Locale.ROOT).singleOrNull()?.let { symbol ->
                    // Alphabet-specific punctuation is selected by the surrounding script.
                    if(symbol=='.' || symbol==',') {
                        val near=nearestLetter
                        when {
                            near!=null && (near in 'А'..'я' || near=='Ё' || near=='ё') -> if(symbol=='.') "......" else ".-.-.-"
                            else -> if(symbol=='.') ".-.-.-" else "--..--"
                        }
                    } else alphabet[symbol]
                }.orEmpty()
                normalized.firstOrNull(Char::isLetter)?.let { nearestLetter=it }
                val start=time
                if(code.isEmpty()) time+=80
                code.forEachIndexed { index,mark ->
                    if(index>0) time+=80
                    val end=time+if(mark=='.') 80 else 240
                    pulses+=MorsePulse(time,end)
                    time=end
                }
                letters+=MorseLetter(start,time,match.range.last+1,code,match.range.first)
            }
            return MorseTimeline(text,pulses,letters,time)
        }
    }
}
