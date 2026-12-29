package app.submarine.ui

import java.util.Locale

private val russianLetters="абвгдежзийклмнопрстуфхцчшщъыьэюя"
private val latinLetters=listOf("a","b","v","g","d","e","zh","z","i","y","k","l","m","n","o","p","r","s","t","u","f","kh","ts","ch","sh","shch","","y","","e","yu","ya")
private fun transliterate(text:String):String=buildString {
    for(letter in text.lowercase(Locale.ROOT).replace('ё','е')) {
        val index=russianLetters.indexOf(letter)
        if(index>=0) append(latinLetters[index]) else append(letter)
    }
}

private val settingsAliases=mapOf(
    "quick" to "quick setup permissions PythonAnywhere API token Firebase push relay Yggdrasil WebRTC auto priority",
    "profile" to "profile name avatar status account QR invitation login logout contact",
    "general" to "Меню сообщения долгое нажатие размытие действия iOS message menu long press actions Стабилизация видео stabilization Запоминать последнюю камеру camera Супер-зум видеокружки zoom general chat privacy cache storage GIF voice audio player keyboard Открывать клавиатуру при ответе reply",
    "appearance" to "Реакции отдельно под сообщением appearance theme glass blur wallpaper fonts colors bubble",
    "privacy" to "privacy security lock PIN biometric password encryption",
    "security" to "security cryptography encryption PQ X-Wing post quantum",
    "notifications" to "Уведомления о транспорте способе доставки прямом соединении Предупреждать об активном VPN ВПН notifications push Firebase relay PythonAnywhere contact invitation background",
    "calls" to "call calls video audio VK TURN STUN WebRTC Yggdrasil diagnostics VPN ping ICE server",
    "network" to "network Yandex Disk WebRTC Yggdrasil STUN TURN VPN direct connection",
    "attachment-storage-search" to "storage cache attachments original archive GIF Yandex Disk",
    "debug-search" to "debug debug mode diagnostics diagnostic log logs журнал логи отладка",
    "about" to "about version update release GitHub",
    "hosting-search" to "PythonAnywhere web hosting server contact group invitation API token renewal",
)

internal fun settingsSearchMatches(query:String,id:String,title:String,subtitle:String):Boolean {
    val aliases=settingsAliases[id].orEmpty()
    return searchMatches(query,title,subtitle,aliases) ||
        searchMatches(transliterate(query),transliterate(title),transliterate(subtitle),aliases)
}
