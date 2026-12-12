package app.submarine

import android.net.Uri
import app.submarine.core.codec
import app.submarine.core.newId
import app.submarine.data.EncryptedFiles
import app.submarine.net.DiskApi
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
    private val mutex=Mutex()
    private val files by lazy { EncryptedFiles(app) }

    suspend fun send(uri:Uri,recipient:String,progress:(Long,Long)->Unit) = withContext(Dispatchers.IO) {
        mutex.withLock {
            checkOpenSharing()
            val repo=app.repository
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
            },progress=progress)
            checkOpenSharing()
            check(repo.identity.id==profile)
            save(record,checkNotNull(operation).copy(enqueuePossible=true))
            val message="Файл без шифрования · $name\n$url"
            if(repo.state.value.groups.any { it.id==recipient })
                repo.sendGroup(recipient,message,emptyList(),shareReceipt=receipt)
            else repo.send(recipient,message,shareReceipt=receipt)
            files.delete(record)
        }
    }

    suspend fun reconcile() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val records=files.recordNames(PREFIX).take(16)
            if(records.isEmpty()) return@withLock
            val repo=app.repository
            val account=YandexAccount(app)
            val api=DiskApi(account)
            try {
                for(record in records) {
                    val operation=codec.decodeFromString<PublicFileOperation>(files.read(record).decodeToString())
                    if(operation.profile!=repo.identity.id) continue
                    val receipt=record.removePrefix(PREFIX)
                    if(receipt in repo.state.value.shareReceipts) {
                        files.delete(record)
                    } else if(!operation.enqueuePossible && account.isSignedIn() && folderId(api)==operation.folder) {
                        api.removeSharedFile(operation.key)
                        files.delete(record)
                    }
                }
            } catch(e:CancellationException) {
                throw e
            } catch(e:Exception) {
                Diagnostics.warning { "Public file reconciliation delayed: ${e.javaClass.simpleName}" }
            }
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
