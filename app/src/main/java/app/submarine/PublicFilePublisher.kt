package app.submarine

import android.net.Uri
import app.submarine.core.codec
import app.submarine.core.newId
import app.submarine.data.EncryptedFiles
import app.submarine.net.DiskApi
import app.submarine.net.sharedName
import app.submarine.net.YandexAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class PublicFileOperation(val profile:String,val folder:String,val key:String,val enqueuePossible:Boolean=false)

internal class PublicFilePublisher(private val app:SubmarineApp) {
    internal data class Pending(val record:String,val profile:String,val name:String)
    private val unresolved=kotlinx.coroutines.flow.MutableStateFlow<List<Pending>>(emptyList())
    val pending:kotlinx.coroutines.flow.StateFlow<List<Pending>> = unresolved
    private val mutex=Mutex()
    private val files by lazy { EncryptedFiles(app) }

    suspend fun send(uri:Uri,recipient:String,progress:(Long,Long)->Unit) = withContext(Dispatchers.IO) {
        mutex.withLock {
            checkOpenSharing()
            val repo=app.repository
            fun checkRecipient() {
                check(repo.state.value.groups.none { it.id==recipient && it.noAdminRelay }) {
                    app.getString(R.string.group_no_admin_relay_public_file)
                }
            }
            checkRecipient()
            val profile=repo.identity.id
            val receipt=newId()
            val record=PREFIX+receipt
            val api=DiskApi(YandexAccount(app))
            val folder=folderId(api)
            var operation:PublicFileOperation?=null
            val (name,url)=api.shareLarge(app.contentResolver,uri,prepare={ key ->
                val prepared=PublicFileOperation(profile,folder,key)
                save(record,prepared)
                operation=prepared
            },beforePublish={
                checkOpenSharing()
                check(folderId(api)==folder) { "Аккаунт Диска изменился" }
                checkRecipient()
            },progress=progress)
            checkOpenSharing()
            check(app.repository===repo && repo.identity.id==profile)
            check(folderId(api)==folder) { "Аккаунт Диска изменился" }
            save(record,checkNotNull(operation).copy(enqueuePossible=true))
            val message="Файл без шифрования · $name\n$url"
            if(repo.state.value.groups.any { it.id==recipient })
                repo.sendGroup(recipient,message,emptyList(),shareReceipt=receipt,publicFileLink=true)
            else repo.send(recipient,message,shareReceipt=receipt)
            files.delete(record)
        }
    }

    suspend fun reconcile() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val records=files.recordNames(PREFIX)
            val review=mutableListOf<Pending>()
            unresolved.value=emptyList()
            if(records.isEmpty()) return@withLock
            val repo=app.repository
            val account=YandexAccount(app)
            val api=DiskApi(account)
            for(record in records) {
                try {
                    val operation=codec.decodeFromString<PublicFileOperation>(files.read(record).decodeToString())
                    if(operation.profile!=repo.identity.id) continue
                    val receipt=record.removePrefix(PREFIX)
                    if(receipt in repo.state.value.shareReceipts) {
                        files.delete(record)
                    } else if(operation.enqueuePossible) {
                        val title=sharedName.matchEntire(operation.key)?.groupValues?.get(1) ?: continue
                        review.add(Pending(record,operation.profile,title))
                    } else if(app.repository===repo && account.isSignedIn() && folderId(api)==operation.folder) {
                        api.removeSharedFile(operation.key)
                        files.delete(record)
                    }
                } catch(e:CancellationException) {
                    throw e
                } catch(e:Exception) {
                    Diagnostics.warning { "Public file reconciliation delayed: ${e.javaClass.simpleName}" }
                }
            }
            unresolved.value=review
        }
    }

    suspend fun resolve(item:Pending,revoke:Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(item in unresolved.value)
            val op=codec.decodeFromString<PublicFileOperation>(files.read(item.record).decodeToString())
            val repo=app.repository
            require(op.enqueuePossible && op.profile==repo.identity.id && item.profile==op.profile)
            if(revoke) {
                val api=DiskApi(YandexAccount(app))
                check(folderId(api)==op.folder && app.repository===repo) { "Подключите исходный аккаунт Диска" }
                check(item.record.removePrefix(PREFIX) !in repo.state.value.shareReceipts)
                api.removeSharedFile(op.key)
            }
            files.delete(item.record)
            unresolved.value=unresolved.value-item
        }
    }

    private fun save(record:String,operation:PublicFileOperation) =
        files.write(record,codec.encodeToString(operation).encodeToByteArray())

    private fun checkOpenSharing() {
        val lock=app.appLock.state.value
        require(lock.ready && !lock.enabled) { "Публичная отправка файла недоступна при включённой защите приложения" }
    }

    private suspend fun folderId(api:DiskApi):String =
        api.api("GET","/resources",mapOf("path" to "app:/","fields" to "resource_id"))
            .getString("resource_id").also { check(it.isNotBlank()) }

    private companion object {
        const val PREFIX="public-file-operation-"
    }
}
