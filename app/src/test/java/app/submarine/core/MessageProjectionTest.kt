package app.submarine.core
import org.junit.Assert.*
import org.junit.Test
class MessageProjectionTest {
 @Test fun attachmentReplacementSurvivesLaterCaptionAndOutOfOrderDelivery() {
  val original=Attachment(newId(),"old.mp3","audio/mpeg",100,"0".repeat(64))
  val replacement=original.copy(id=newId(),name="new.mp3",sha256="1".repeat(64))
  val base=Event(chatId="peer",origin="peer",attachment=original)
  val edit=base.copy(id=newId(),kind=Kind.EDIT,revision=1,attachment=replacement)
  val caption=edit.copy(id=newId(),revision=2,text="Подпись",attachment=null)
  listOf(base,edit,caption).forEach(::validateEvent)
  val message=messages(VaultState(events=listOf(caption,edit,base)),"peer","self").single()
  assertEquals(base.id,message.base.id)
  assertEquals(replacement,message.base.attachment)
  assertEquals("Подпись",message.text)
  assertTrue(message.attachmentEdited)
  assertTrue(message.textEdited)
 }
 @Test fun albumCaptionAndPhotoEditsAreIndependent() {
  val photo=Attachment(newId(),"first.jpg","image/jpeg",100,"0".repeat(64))
  val original=Event(chatId="peer",origin="peer",albumId=newId(),text="Подпись",attachment=photo)
  val photoEdit=original.copy(id=newId(),kind=Kind.EDIT,revision=1,albumId="",attachment=photo.copy(id=newId()))
  val removeCaption=photoEdit.copy(id=newId(),revision=2,text="",attachment=null)
  val restoreCaption=removeCaption.copy(id=newId(),revision=3,text=original.text)
  fun projected(vararg events:Event)=messages(VaultState(events=events.toList()),"peer","self").single()
  val changedPhoto=projected(photoEdit,original)
  assertTrue(changedPhoto.attachmentEdited)
  assertFalse(changedPhoto.textEdited)
  val removed=projected(removeCaption,original)
  assertTrue(removed.textEdited)
  assertFalse(removed.attachmentEdited)
  val restored=projected(restoreCaption,photoEdit,removeCaption,original)
  assertEquals(original.text,restored.text)
  assertTrue(restored.textEdited)
  assertTrue(restored.attachmentEdited)
 }
 @Test fun localNameSurvivesProfileUpdatesAndHistoryRoundTrip() {
  val original=Peer("id","Старое имя","")
  val renamed=original.copy(localName="Друг").copy(name="Новое имя")
  val decoded=codec.decodeFromString(Peer.serializer(),codec.encodeToString(Peer.serializer(),renamed))
  assertEquals("Друг",decoded.displayName)
  assertEquals("Новое имя",decoded.copy(localName="").displayName)
  assertEquals("Старое имя",codec.decodeFromString<Peer>("""{"id":"id","name":"Старое имя","host":""}""").displayName)
 }
 private fun reference(state: VaultState,chat: String,self: String): List<Message> {
  val events = state.events.filter { it.chatId == chat }
  return events.filter { it.kind == Kind.MESSAGE && it.id !in state.hiddenMessages }.distinctBy { it.origin to it.messageId }.map { base ->
   val changes = events.filter { it.messageId == base.messageId && it.origin == base.origin }
   val edit = changes.filter { it.kind == Kind.EDIT && it.revision > 0 }.maxWithOrNull(compareBy<Event> { it.revision }.thenBy { it.id })
   Message(base,edit?.text ?: base.text,edit != null,changes.any { it.kind == Kind.DELETE },base.id in state.delivered || chat == self,
    events.any { it.kind == Kind.READ && it.messageId == base.messageId && it.targetAuthor == base.origin && it.origin == chat && base.origin == self })
  }.sortedWith(compareBy<Message> { it.base.timestamp }.thenBy { it.base.id })
 }
 @Test fun indexedProjectionMatchesHistorySemantics() {
  val events = (0..999).flatMap { i ->
   val base = Event(chatId = if(i%5 == 0) "other" else "peer",origin = if(i%2 == 0) "self" else "peer",text = "text$i",timestamp = i.toLong()+1)
   buildList {
    add(base)
    if(i%3 == 0) add(base.copy(id = newId(),kind = Kind.EDIT,revision = 1,text = "edit"))
    if(i%7 == 0) add(base.copy(id = newId(),kind = Kind.DELETE))
    if(i%4 == 0) add(base.copy(id = newId(),origin = "peer",targetAuthor = "self",kind = Kind.READ))
    if(i%9 == 0) add(base.copy(id = newId(),origin = "stranger",kind = Kind.EDIT,revision = 9,text = "must not replace"))
   }
  }
  val state = VaultState(events = events,hiddenMessages = events.take(5).map { it.id }.toSet(),delivered = events.take(100).map { it.id }.toSet())
  for(chat in listOf("peer","other","self")) assertEquals(reference(state,chat,"self"),messages(state,chat,"self"))
 }
 @Test fun uploadIsNotDeliveryAndReadTakesPrecedence() {
  val event = Event(chatId = "peer",origin = "self",text = "text")
  val message = Message(event,event.text,false,false,false,false)
  assertEquals("в очереди",deliveryLabel(message,"self",emptySet()))
  assertEquals("на Диске",deliveryLabel(message,"self",setOf(event.id)))
  assertEquals("доставлено",deliveryLabel(message.copy(delivered = true),"self",setOf(event.id)))
  assertEquals("прочитано",deliveryLabel(message.copy(delivered = true,read = true),"self",setOf(event.id)))
 }
}
