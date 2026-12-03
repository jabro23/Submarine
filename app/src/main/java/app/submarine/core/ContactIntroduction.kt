package app.submarine.core

import kotlinx.serialization.Serializable

internal data class ContactCard(val token: String, val contact: String, val name: String) {
    fun asText() = "Контакт · $name\nsubmarine-contact:$token:$contact"
}

internal fun contactCard(text: String): ContactCard? {
    val lines = text.split('\n', limit=3)
    if (lines.size!=2 || !lines[0].startsWith("Контакт · ") || !lines[1].startsWith("submarine-contact:")) return null
    val fields=lines[1].removePrefix("submarine-contact:").split(':')
    val name=lines[0].removePrefix("Контакт · ")
    if(fields.size!=2 || name.length !in 1..64 || !validId(fields[0]) || !contactFingerprint(fields[1])) return null
    return ContactCard(fields[0],fields[1],name)
}

internal fun contactFingerprint(value: String) = value.length==64 && value.all { it in '0'..'9' || it in 'a'..'f' }

@Serializable data class ContactIntroduction(
    val id: String,
    val card: String,
    val route: List<String>,
    val invitation: String,
    val answer: Boolean = false
) {
    internal fun valid(group: String) =
        validId(id) && validId(card) && route.size in 3..4 && route.distinct().size==route.size &&
            route.all(::contactFingerprint) && (group.isEmpty() && route.size==3 || validId(group))
}
