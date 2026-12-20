package app.submarine.net

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import app.submarine.CallService
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.*

enum class CallPhase { PERMISSION, OUTGOING, INCOMING, CONNECTING, ACTIVE, ENDED }
data class IceEndpoint(val type:String,val address:String?,val port:Int?,val protocol:String?)
data class CallIceRoute(val local:IceEndpoint,val remote:IceEndpoint)

data class CallState(val id: String,val peer: String,val phase: CallPhase,val incoming: Boolean = false,val connectedAt: Long = 0,val rttMs: Long? = null,val muted: Boolean = false,val speaker: Boolean = false,val detail: String = "",val startedAt: Long = System.currentTimeMillis(),val recording:Boolean=false,val canInvite:Boolean=false,val inviting:Boolean=false,val member:RoomMember?=null,val videoAvailable:Boolean=false,val localVideo:Boolean=false,val remoteVideo:Boolean=false,val frontCamera:Boolean=true,val conferenceInvite:Boolean=false,val videoRequest:Boolean=false,val turnFailure:Boolean=false,val verificationPage:String?=null,val awaitingVk:Boolean=false,val needsVkSetup:Boolean=false,val needsVkLogin:Boolean=false,val authorizationAttempt:String?=null,val automaticVkAttempted:Boolean=false,val iceRoute:CallIceRoute?=null,
    val automaticVkLoginAttempted:Boolean=false,val vkLoginSilently:Boolean=false,
    val continuingWith:RoomMember?=null,val vkAuthorizationInteractive:Boolean=false,val viaRelay:Boolean?=null,
    val viaYggdrasil:Boolean=false,val memberOnline:Boolean=false,val memberViaRelay:Boolean?=null)

private fun selectedCallRoute(report:RTCStatsReport):Pair<Number?,CallIceRoute?> {
    val items=report.statsMap
    val selected=items.values.firstNotNullOfOrNull { stat ->
        if(stat.type=="transport") (stat.members["selectedCandidatePairId"] as? String)?.let(items::get) else null
    }?.takeIf { it.members["state"]=="succeeded" } ?: items.values.firstOrNull { it.type=="candidate-pair" && it.members["state"]=="succeeded" && it.members["nominated"]==true }
    val rtt=selected?.members?.get("currentRoundTripTime") as? Number
    val route=if(selected!=null) {
        fun candidate(key:String):IceEndpoint? {
            val fields=(selected.members[key] as? String)?.let(items::get)?.members ?: return null
            return IceEndpoint(fields["candidateType"] as? String ?: return null,
                (fields["address"] ?: fields["ip"]) as? String,(fields["port"] as? Number)?.toInt(),
                fields["protocol"] as? String)
        }
        val local=candidate("localCandidateId")
        val remote=candidate("remoteCandidateId")
        if(local!=null && remote!=null) CallIceRoute(local,remote) else null
    } else null
    return rtt to route
}

/** Audio never starts before an explicit user action and RECORD_AUDIO grant. */
class CallController(private val context: Context,private val repo: Repository,private val transport: DirectTransport,
    private val hasVkSession:()->Boolean={ app.submarine.ui.VkWebSession.refresh() },
    private val outgoingTurn:suspend ()->TurnConfiguration? = { (context.applicationContext as app.submarine.SubmarineApp).vkTurn.outgoing() }) {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow<CallState?>(null)
    val state = mutable.asStateFlow()
    private var factory: PeerConnectionFactory? = null
    @Volatile private var recorder: CallRecording? = null
    private var audioDevice: org.webrtc.audio.JavaAudioDeviceModule? = null
    private var pc: PeerConnection? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private val closedCalls = mutableMapOf<String,Long>()
    val contacts get()=repo.state.value.peers
    private var control:CallControl?=null
    private var promotedLeg:ConferenceLeg?=null
    private fun activeConnection() = promotedLeg?.pc ?: pc
    private var room:CallRoom?=null
    private var egl:EglBase?=null
    internal var video:CallVideo?=null
        private set
    private var peerVideo=false
    private var speakerBeforeVideo:Boolean?=null
    private val servers=RtcServers(context)
    private var offeredStun=emptyList<String>()
    private var activeTurn: TurnConfiguration? = null
    private val turnStore get() = (context.applicationContext as app.submarine.SubmarineApp).vkTurn
    private var preparing: String? = null
    private var serviceStart: Pair<String,CompletableDeferred<Boolean>>? = null
    private var foregroundCallId: String? = null
    internal var floatingCameraMode: ((String,Boolean)->Boolean)? = null
    internal var cameraRetainedForFloatingCall = false
        private set
    private var remoteOffer: String? = null
    private val waitingTone = CallWaitingTone(context)
    internal val sonarLoop get() = waitingTone.loop
    private var pendingVideoSpeaker:Job?=null
    private val proximity:CallProximity = CallProximity(context,::protectEarpiece)
    private var dismissJob: Job? = null
    private var deadline: Job? = null
    private var stats: Job? = null
    private var poorSince = 0L
    private var lastQualityCue = 0L
    private val earlyIce = mutableListOf<Pair<String,CallSignal>>()
    private val pendingIce = mutableListOf<IceCandidate>()
    private var remoteSet = false
    private var localAnnounced = false
    private var iceGathered=CompletableDeferred<Unit>()
    private val localIce = mutableListOf<IceCandidate>()
    private var remoteYggKey:String?=null
    private var yggLocalMedia:YggLocalMedia?=null
    private var yggRelayPort:Int?=null
    private var yggRelayJob:Job?=null
    private val audio = context.getSystemService(AudioManager::class.java)
    private var oldMode = AudioManager.MODE_NORMAL
    private var oldSpeaker = false
    private var audioConfigured = false
    private var focusRequest: android.media.AudioFocusRequest? = null
    @Volatile private var audioPausedForFocus = false
    init { transport.onCallSignal = { peer,signal -> scope.launch { receive(peer,signal) } } }
    fun start(peer: String,videoRequest:Boolean=false) {
        if(!repo.state.value.callsEnabled) return
        if(mutable.value?.phase?.let { it != CallPhase.ENDED } == true) return
        if(repo.state.value.peers.none { it.id == peer }) return
        activeTurn = null; remoteOffer = null; offeredStun=emptyList()
        if(!app.submarine.BackgroundConnection.directRestrictedNow()) servers.warmUp(scope)
        mutable.value = CallState(newId(),peer,CallPhase.PERMISSION,videoRequest=videoRequest,detail = "Для звонка нужен доступ к микрофону")
    }
    fun accept() { if(!repo.state.value.callsEnabled) return; val s = mutable.value ?: return; if(s.phase == CallPhase.INCOMING) mutable.value = s.copy(phase = CallPhase.PERMISSION,detail = "Для ответа нужен доступ к микрофону") }
    fun microphoneDenied() { mutable.value?.takeIf { it.phase == CallPhase.PERMISSION }?.let { mutable.value = it.copy(detail = "Микрофон не разрешён. Разрешите доступ, чтобы продолжить звонок.") } }
    internal fun openAuthorization(id:String,page:String) {
        val call=mutable.value ?: return
        if(call.id!=id || !call.awaitingVk || call.authorizationAttempt!=null || !trustedVkPage(page)) return
        mutable.value=call.copy(verificationPage=page,authorizationAttempt=newId(),vkLoginSilently=false,
            vkAuthorizationInteractive=true,detail="Ожидаем подтверждения VK")
    }
    private fun authorizing(id:String,attempt:String)=mutable.value?.takeIf {
        it.id==id && it.awaitingVk && it.phase==CallPhase.PERMISSION && it.authorizationAttempt==attempt
    }
    internal fun cancelAuthorization(id:String,attempt:String) {
        val call=authorizing(id,attempt) ?: return
        mutable.value=call.copy(authorizationAttempt=null,detail="Проверка закрыта. Вызов ожидает подключения.")
    }
    internal fun authorizationNeedsVkLogin(id: String, attempt: String, page: String) {
        val call = authorizing(id, attempt) ?: return
        val loginPage=page.takeIf(::trustedVkPage) ?: VK_MOBILE_LOGIN
        val detail=context.getString(app.submarine.R.string.vk_call_manual_login)
        if(call.vkAuthorizationInteractive) {
            mutable.value=call.copy(needsVkLogin=true,verificationPage=loginPage,
                authorizationAttempt=newId(),vkLoginSilently=false,detail=detail)
        } else pauseForVk(call,detail,loginPage,needsLogin=true)
    }
    internal fun authorizationFailed(id:String,attempt:String,reason:String) {
        val call=authorizing(id,attempt) ?: return
        val backup = receivedVkLink(call)
        if (turnStore.state.value.enabled && backup != null && backup != call.verificationPage) {
            mutable.value=call.copy(verificationPage=backup,authorizationAttempt=newId(),detail="Пробуем ссылку собеседника…")
        } else mutable.value=call.copy(authorizationAttempt=null,detail=reason)
    }
    // Native provider callback. A navigation or JavaScript message is not proof of authorization.
    internal fun authorizationSucceeded(id:String,attempt:String,configuration:TurnConfiguration) {
        val call=authorizing(id,attempt) ?: return
        if(!validTurnConfiguration(configuration)) {
            authorizationFailed(id,attempt,"Параметры звонка недействительны. Повторите проверку.")
            return
        }
        if(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            authorizationFailed(id,attempt,"Разрешите доступ к микрофону и повторите проверку.")
            return
        }
        continuePendingCall(call,false,configuration)
    }
    internal fun completeVkLogin(id:String,attempt:String,signedIn:Boolean):Boolean {
        val call=authorizing(id,attempt)?.takeIf { it.needsVkLogin } ?: return false
        if(!signedIn) {
            mutable.value=call.copy(authorizationAttempt=null,vkLoginSilently=false,
                detail=context.getString(app.submarine.R.string.vk_call_manual_login))
            return false
        }
        val status=turnStore.state.value
        val link=status.link.takeIf { status.enabled && status.message!=VK_LINK_EXPIRED && validVkCallLink(it) }
            ?: receivedVkLink(call)
        if(link==null) continuePendingCall(call,false)
        else mutable.value=call.copy(verificationPage=link,authorizationAttempt=newId(),needsVkLogin=false,
            vkLoginSilently=false,vkAuthorizationInteractive=false,detail=context.getString(app.submarine.R.string.vk_call_resume_turn))
        return true
    }

    fun resumeAfterVk(id:String,direct:Boolean=false) {
        val call=mutable.value ?: return
        if(call.id!=id || !call.awaitingVk || call.phase!=CallPhase.PERMISSION || call.authorizationAttempt!=null) return
        continuePendingCall(call,direct)
    }
    private fun continuePendingCall(call:CallState,direct:Boolean,configuration:TurnConfiguration?=null) {
        mutable.value=call.copy(awaitingVk=false,needsVkSetup=false,needsVkLogin=false,vkLoginSilently=false,
            authorizationAttempt=null,verificationPage=null,detail="Подготавливаем соединение")
        prepareCall(direct,configuration)
    }
    fun microphoneGranted() = prepareCall(false)
    private fun prepareCall(direct:Boolean,authorizedTurn:TurnConfiguration?=null) {
        val s = mutable.value ?: return
        if(!repo.state.value.callsEnabled || s.awaitingVk || s.phase != CallPhase.PERMISSION || ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        scope.launch {
            try {
                if(preparing == s.id) return@launch
                preparing = s.id
                if(!app.submarine.BackgroundConnection.directRestrictedNow()) servers.warmUp(scope)
                if(!s.incoming && runCatching { prepareAudioRoute(s) }.isSuccess) {
                    proximity.start()
                }
                val config = try {
                    if(authorizedTurn!=null) authorizedTurn
                    else if(direct) null
                    else if(s.incoming) {
                        val enabled=turnStore.enabled()
                        val restricted=app.submarine.BackgroundConnection.directRestrictedNow()
                        val preference=servers.preferVk && enabled && !restricted &&
                            runCatching(hasVkSession).getOrDefault(false)
                        when(incomingIce(restricted,enabled,turnStore.state.value.prepared,preference)) {
                            IncomingIce.DIRECT -> null
                            IncomingIce.RESTRICTED -> if(enabled) activeTurn?.takeIf { validTurnConfiguration(it) } ?: outgoingTurn() else null
                            IncomingIce.LOCAL_VK -> try { outgoingTurn() }
                                catch(e:CancellationException) { throw e }
                                catch(_:Exception) { null }
                        }
                    } else outgoingTurn()
                } catch(e: CancellationException) {
                    throw e
                } catch(e: VkVerificationRequired) {
                    if(mutable.value?.id==s.id && mutable.value?.phase==CallPhase.PERMISSION) {
                        val page=e.page.takeIf { it.isNotEmpty() }
                        pauseForVk(s,if(page==null) "VK запросил проверку, но не передал ссылку на неё. Можно открыть приглашение VK вручную." else "Ожидаем подтверждения VK",page,needsSetup=page==null)
                    }
                    return@launch
                } catch(e: VkLoginRequired) {
                    if(mutable.value?.id==s.id && mutable.value?.phase==CallPhase.PERMISSION) {
                        val page=e.page?.takeIf(::trustedVkPage) ?: VK_MOBILE_LOGIN
                        pauseForVk(s,context.getString(app.submarine.R.string.vk_call_manual_login),page,needsLogin=true)
                    }
                    return@launch
                } catch(e: Exception) {
                    if(mutable.value?.id == s.id && mutable.value?.phase == CallPhase.PERMISSION) {
                        val detail=when(e) {
                            is VkLinkExpired -> VK_LINK_EXPIRED
                            is VkSessionMissing -> context.getString(
                                if(e.hasCallLink) app.submarine.R.string.vk_join_to_continue
                                else app.submarine.R.string.vk_add_link_to_continue
                            )
                            else -> "Не удалось подготовить VK TURN для звонка."
                        }
                        if(s.incoming && (e !is VkSessionMissing || !e.hasCallLink && receivedVkLink(s)==null)) {
                            finish(detail,true,turnFailure=true)
                        } else pauseForVk(s,detail,null,needsSetup=e is VkSessionMissing || e is VkLinkExpired)
                    }
                    return@launch
                }
                if(!repo.state.value.callsEnabled || mutable.value?.id != s.id || mutable.value?.phase != CallPhase.PERMISSION) return@launch
                if(config==null && app.submarine.BackgroundConnection.directRestrictedNow()) {
                    val detail="Для голосового канала в этой сети нужны параметры VK TURN."
                    if(s.incoming) finish(detail,true,turnFailure=true)
                    else pauseForVk(s,detail,null,needsSetup=true)
                    return@launch
                }
                activeTurn = config
                if(!awaitCallService(s.id)) {
                    if(mutable.value?.id==s.id && mutable.value?.phase==CallPhase.PERMISSION) {
                        finish("Не удалось запустить службу звонка. Откройте приложение и повторите вызов.",true)
                    }
                    return@launch
                }
                if(mutable.value?.id!=s.id || mutable.value?.phase!=CallPhase.PERMISSION) return@launch
                configure(s)
                proximity.start()
                mutable.value = s.copy(phase = if(s.incoming) CallPhase.CONNECTING else CallPhase.OUTGOING,detail = if(s.incoming) "Устанавливаем соединение" else "Вызываем собеседника")
                if(!s.incoming) waitingTone.start()
                timeout(s.id,if(s.incoming) 45_000 else CALL_RING_TIMEOUT_MS)
                if(s.incoming) setRemote(SessionDescription(SessionDescription.Type.OFFER,remoteOffer ?: error("Нет приглашения"))) { createDescription(false) }
                else createDescription(true)
            } catch(e: CancellationException) { throw e } catch(e: Exception) {
                app.submarine.Diagnostics.warning { "call preparation failed (${e.javaClass.simpleName})" }
                if(mutable.value?.id==s.id) finish("Не удалось открыть аудио. Проверьте разрешение микрофона и повторите звонок.",true)
            }
        }
    }
    private suspend fun awaitCallService(id:String):Boolean {
        val ready=CompletableDeferred<Boolean>()
        serviceStart=id to ready
        try {
            ContextCompat.startForegroundService(context,Intent(context,CallService::class.java)
                .putExtra(CallService.EXTRA_CALL_ID,id))
            return withTimeoutOrNull(8_000L) { ready.await() } == true
        } finally {
            if(serviceStart?.second===ready) serviceStart=null
        }
    }

    internal fun callServiceStarted(id:String,promoted:Boolean):Boolean {
        val ready=serviceStart?.takeIf { it.first==id }?.second ?: return false
        val call=mutable.value
        val active=promoted && call?.id==id && call.phase==CallPhase.PERMISSION && !ready.isCompleted
        if(active) foregroundCallId=id
        ready.complete(active)
        return active
    }
    private fun receivedVkLink(call:CallState):String? {
        val state=repo.state.value
        return state.contactVkInvites[call.peer]?.link?.takeIf {
            state.acceptVkInvites && validVkCallLink(it) && it != turnStore.state.value.link
        }
    }
    private fun pauseForVk(call:CallState,detail:String,page:String?,needsSetup:Boolean=false,needsLogin:Boolean=false) {
        preparing=null
        waitingTone.stop()
        proximity.stop()
        releaseAudioRoute()
        val status = turnStore.state.value
        val callPage = status.link.takeIf { status.enabled && status.message != VK_LINK_EXPIRED && validVkCallLink(it) }
            ?: receivedVkLink(call)
        val retryJoin=needsLogin && !call.automaticVkAttempted && callPage!=null && runCatching(hasVkSession).getOrDefault(false)
        val loginRequired=needsLogin && !retryJoin
        val candidate=when {
            retryJoin -> callPage
            loginRequired -> page ?: VK_MOBILE_LOGIN
            else -> page ?: callPage
        }
        val automatic=retryJoin || !loginRequired && status.enabled && !call.automaticVkAttempted && candidate!=null
        val automaticLogin=loginRequired && !call.automaticVkLoginAttempted
        mutable.value=call.copy(
            awaitingVk=true,
            needsVkSetup=needsSetup || candidate==null,
            needsVkLogin=loginRequired,
            verificationPage=candidate,
            authorizationAttempt=if(automatic || automaticLogin) newId() else null,
            automaticVkAttempted=call.automaticVkAttempted || automatic,
            automaticVkLoginAttempted=call.automaticVkLoginAttempted || automaticLogin,
            vkLoginSilently=automaticLogin,
            vkAuthorizationInteractive=false,
            detail=when {
                automaticLogin -> context.getString(app.submarine.R.string.vk_call_try_login)
                automatic -> "Подключаемся к VK…"
                else -> detail
            }
        )
    }
    private fun prepareAudioRoute(call:CallState) {
        if(audioConfigured) return
        focusRequest = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change ->
                scope.launch { onCallAudioFocusChanged(call.id, change) }
            }.build()
        check(audio.requestAudioFocus(focusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        oldMode = audio.mode; oldSpeaker = audio.isSpeakerphoneOn; audioConfigured = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION; setSpeaker(false)
    }
    internal fun onCallAudioFocusChanged(callId: String, change: Int) {
        val call = mutable.value
        if (!audioConfigured || call?.id != callId || call.phase == CallPhase.ENDED) return
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> pauseCallAudioForFocus(true)
            AudioManager.AUDIOFOCUS_GAIN -> pauseCallAudioForFocus(false)
            AudioManager.AUDIOFOCUS_LOSS -> finish("Звонок прерван другим аудиовызовом",true)
        }
    }

    private fun pauseCallAudioForFocus(paused: Boolean) {
        if (audioPausedForFocus == paused) return
        audioPausedForFocus = paused
        audioDevice?.setMicrophoneMute(paused)
        audioDevice?.setSpeakerMute(paused)
    }

    private fun releaseAudioRoute() {
        if(audioConfigured) { if(android.os.Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice() else audio.isSpeakerphoneOn = oldSpeaker; audio.mode = oldMode; audioConfigured = false }
        focusRequest?.let { audio.abandonAudioFocusRequest(it) }; focusRequest = null
        pauseCallAudioForFocus(false)
    }
    private fun configure(call: CallState) {
        if(factory == null) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            audioDevice = org.webrtc.audio.JavaAudioDeviceModule.builder(context)
                .setSamplesReadyCallback { samples -> if(!audioPausedForFocus && mutable.value?.muted==false) recorder?.append(samples,true) }
                .setPlaybackSamplesReadyCallback { samples -> if(!audioPausedForFocus) recorder?.append(samples,false) }
                .createAudioDeviceModule()
            egl=runCatching { EglBase.create() }.getOrNull()
            val builder=PeerConnectionFactory.builder().setAudioDeviceModule(audioDevice)
            egl?.let {
                builder.setVideoEncoderFactory(DefaultVideoEncoderFactory(it.eglBaseContext,true,true))
                builder.setVideoDecoderFactory(DefaultVideoDecoderFactory(it.eglBaseContext))
            }
            factory=builder.createPeerConnectionFactory()
        }
        prepareAudioRoute(call)
        val restricted=app.submarine.BackgroundConnection.directRestrictedNow()
        val relays=activeTurn?.servers?.map { server ->
            PeerConnection.IceServer.builder(server.connectionUrls()).setUsername(server.username)
                .setPassword(server.credential).createIceServer()
        }.orEmpty()
        val discovery=if(restricted) emptyList() else servers.ordered(offeredStun).map { PeerConnection.IceServer.builder(it).createIceServer() }
        val config=PeerConnection.RTCConfiguration(relays+discovery)
        if(relayOnly(restricted,call.incoming,activeTurn!=null)) config.iceTransportsType=PeerConnection.IceTransportsType.RELAY
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        if(repo.state.value.experimentalVideo && (!call.incoming || remoteOffer?.contains("m=video ")==true)) {
            video=egl?.let { CallVideo(context,it,factory!!) }
        }
        val primaryVideo=video
        val remoteFrames=primaryVideo?.remote
        val gathered=CompletableDeferred<Unit>()
        iceGathered=gathered
        val interfaceAddresses=repo.addresses().toSet()
        pc = factory!!.createPeerConnection(config,object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) { app.submarine.Diagnostics.info { "rtc signaling=$s" } }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                app.submarine.Diagnostics.info { "rtc ice=$s incoming=${call.incoming}" }
                scope.launch { if(mutable.value?.id != call.id || mutable.value?.phase == CallPhase.ENDED || mutable.value?.continuingWith != null) return@launch
                    when(s) {
                        PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED -> {
                            waitingTone.stop()
                            deadline?.cancel()
                            if(mutable.value?.phase != CallPhase.ACTIVE) scope.launch { app.submarine.ui.playCallCue(true) }
                            mutable.value = mutable.value!!.copy(phase = CallPhase.ACTIVE,connectedAt = mutable.value!!.connectedAt.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),detail = "Защищённый голосовой канал")
                            pollStats(call.id)
                            prepareYggRelay()
                        }
                        PeerConnection.IceConnectionState.FAILED -> if(canTryYggRelay()) {
                            mutable.value=mutable.value?.copy(phase=CallPhase.CONNECTING,detail=context.getString(app.submarine.R.string.ygg_media_connecting))
                            prepareYggRelay()
                            timeout(call.id,15_000)
                        } else if(activeTurn!=null && mutable.value?.connectedAt==0L) {
                            // Disk can deliver the answer after the first unsuccessful connectivity checks.
                            if(mutable.value?.phase==CallPhase.CONNECTING)
                                mutable.value=mutable.value?.copy(detail="Ожидаем согласования канала через VK TURN")
                        } else if (!continueConference()) finish("Не удалось установить голосовой канал. Проверьте доступность сети на обоих устройствах.",true)
                        PeerConnection.IceConnectionState.DISCONNECTED -> { if (room?.canContinue == true) return@launch; if(mutable.value?.phase == CallPhase.ACTIVE) scope.launch { app.submarine.ui.playCallCue(false) }; mutable.value = mutable.value!!.copy(phase = CallPhase.CONNECTING,detail = "Восстанавливаем соединение"); prepareYggRelay(); timeout(call.id,45_000) }
                        else -> Unit
                    }
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
                if(s==PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
                app.submarine.Diagnostics.info { "rtc gathering=$s" }
            }
            override fun onIceCandidate(c: IceCandidate) {
                servers.candidate(c)
                app.submarine.Diagnostics.info { "rtc local candidate type="+c.sdp.substringAfter(" typ ","unknown").substringBefore(" ") }
                scope.launch {
                    if(mutable.value?.id!=call.id || mutable.value?.phase==CallPhase.ENDED || promotedLeg!=null) return@launch
                    if(yggLocalMedia==null && c.sdpMLineIndex==0) yggLocalMedia=parseYggLocalMedia(c,interfaceAddresses)
                    if(localAnnounced) send(CallSignalKind.ICE,c.sdp,c.sdpMid.orEmpty(),c.sdpMLineIndex)
                    else if(localIce.size<128) localIce.add(c)
                    prepareYggRelay()
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onAddTrack(receiver:RtpReceiver,mediaStreams:Array<out MediaStream>) {
                if(remoteFrames!=null) (receiver.track() as? VideoTrack)?.addSink(remoteFrames)
            }
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
        }) ?: error("Не удалось создать WebRTC")
        source = factory!!.createAudioSource(MediaConstraints())
        track = factory!!.createAudioTrack("microphone",source)
        pc!!.addTrack(track,listOf("submarine"))
        video?.let { pc!!.addTrack(it.track,listOf("submarine")) }
        control=CallControl(scope,pc!!,{
            scope.launch {
                repeat(4) { attempt ->
                    val current=mutable.value
                    if(current?.id!=call.id || current.phase==CallPhase.ENDED || promotedLeg!=null || attempt>0 && current.canInvite) return@launch
                    hello(primaryVideo!=null,true)
                    delay(1500)
                }
            }
        },{ data ->
            if(promotedLeg==null) receiveControl(call.id,data,primaryVideo!=null)
        })
        room=CallRoom(call,repo,scope,{ peer,id,emit,fail,open,message ->
            if (video == null && repo.state.value.experimentalVideo) {
                video = egl?.let { CallVideo(context,it,factory!!) }
            }
            ConferenceLeg(peer,id,scope,factory!!,config,track!!,emit,fail,open,message,video)
        },{ control?.send(it)==true },{ peer,signal ->
            runCatching {
                if(signal.kind==CallSignalKind.END) transport.discardCall(peer,signal.callId)
                val shareTurn = turnStore.state.value.sharesOnOffer(peer,signal.kind,call.incoming)
                transport.signal(peer,signal.copy(turn=activeTurn.takeIf { shareTurn },body=if(signal.kind==CallSignalKind.OFFER) withStunHints(signal.body) else signal.body))
            }.isSuccess
        },{ member,pending ->
            if(member!=null || pending) {
                stopCamera(); setRemoteCamera(false)
            }
            mutable.value=mutable.value?.let { current ->
                current.copy(member=member,inviting=pending,videoAvailable=member==null && !pending && peerVideo && (promotedLeg?.supportsVideo ?: (primaryVideo!=null)),
                    memberOnline=current.memberOnline && member!=null && current.member?.id==member.id,
                    memberViaRelay=current.memberViaRelay.takeIf { member!=null && current.member?.id==member.id })
            }
        },::notice,lastPeerLeft={ finish("Звонок завершён",false) })
    }
    private fun hello(supportsVideo: Boolean, requestReply: Boolean) {
        control?.send(org.json.JSONObject().put("t","hello").put("video",supportsVideo).put("requestReply",requestReply))
    }

    private fun receiveControl(id: String, data: org.json.JSONObject, supportsVideo: Boolean) {
        val current = mutable.value ?: return
        if (current.id != id || current.phase == CallPhase.ENDED) return
        when (data.optString("t")) {
            "hello" -> {
                if (data.optBoolean("requestReply")) hello(supportsVideo,false)
                peerVideo = data.optBoolean("video")
                mutable.value = current.copy(canInvite=true,videoAvailable=supportsVideo && peerVideo && current.member==null && !current.inviting)
            }
            "camera" -> if (current.videoAvailable) setRemoteCamera(data.optBoolean("on"))
            "depart" -> if (!continueConference()) finish("Звонок завершён",false)
            else -> room?.fromPrimary(data)
        }
    }

    private fun observer(onCreated: (SessionDescription)->Unit = {},onSet: ()->Unit = {}): SdpObserver {
        val session = mutable.value?.id
        return object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) { scope.launch { if(mutable.value?.id == session && mutable.value?.phase != CallPhase.ENDED) onCreated(sdp) } }
        override fun onSetSuccess() { scope.launch { if(mutable.value?.id == session && mutable.value?.phase != CallPhase.ENDED) onSet() } }
        override fun onCreateFailure(error: String) { scope.launch { if(mutable.value?.id == session) finish("Не удалось подготовить параметры звонка",true) } }
        override fun onSetFailure(error: String) { scope.launch { if(mutable.value?.id == session) finish("Не удалось согласовать параметры звонка",true) } }
    }
    }
    private fun createDescription(offer: Boolean) {
        val callback = observer(onCreated = { sdp -> pc?.setLocalDescription(observer(onSet = { val session = mutable.value?.id
            val gathered=iceGathered
            scope.launch {
                // Disk signaling has high per-packet latency: include gathered candidates in SDP.
                withTimeoutOrNull(1200) { gathered.await() }
                if(mutable.value?.id != session || mutable.value?.phase == CallPhase.ENDED) return@launch
                val description = pc?.localDescription?.description ?: return@launch
                val body=if(offer && mutable.value?.videoRequest==true) description.replaceFirst("m=", "a=x-submarine-video-call:1\r\nm=") else description
                send(if(offer) CallSignalKind.OFFER else CallSignalKind.ANSWER,body)
                localAnnounced = true
                prepareYggRelay()
                // Only trickle candidates not already included in the description.
                localIce.filterNot { description.contains(it.sdp.trim()) }.forEach { send(CallSignalKind.ICE,it.sdp,it.sdpMid.orEmpty(),it.sdpMLineIndex) }
                localIce.clear()
            } }),sdp) })
        if(offer) pc?.createOffer(callback,MediaConstraints()) else pc?.createAnswer(callback,MediaConstraints())
    }
    private fun setRemote(sdp: SessionDescription,done: ()->Unit = {}) {
        remoteYggKey=readYggCallHint(sdp.description)
        pc?.setRemoteDescription(observer(onSet = { remoteSet = true; pendingIce.forEach { val accepted = pc?.addIceCandidate(it); app.submarine.Diagnostics.info { "rtc buffered candidate accepted=$accepted" } }; pendingIce.clear(); done(); prepareYggRelay() }),sdp)
    }

    private fun canTryYggRelay():Boolean {
        val call=mutable.value ?: return false
        return (call.phase==CallPhase.CONNECTING || call.phase==CallPhase.ACTIVE) &&
            repo.state.value.yggdrasilEnabled && !call.conferenceInvite && call.member==null &&
            promotedLeg==null && remoteSet && localAnnounced && yggLocalMedia!=null && remoteYggKey!=null &&
            transport.yggdrasil.localAddress()?.let(::isYggNode)==true
    }

    private fun prepareYggRelay() {
        val call=mutable.value ?: return
        if(!canTryYggRelay() || yggRelayJob?.isActive==true || yggRelayPort!=null) return
        val connection=pc ?: return
        val peer=remoteYggKey ?: return
        val media=yggLocalMedia ?: return
        yggRelayJob=scope.launch {
            delay(4_000)
            if(mutable.value?.id!=call.id || pc!==connection || !canTryYggRelay()) return@launch
            var port=0
            var retained=false
            try {
                withContext(Dispatchers.IO+NonCancellable) { port=openYggCallRelay(call.id,peer,media) }
                if(port==0 || !isActive || mutable.value?.id!=call.id || pc!==connection) return@launch
                retained=connection.addIceCandidate(media.relayCandidate(port))
                if(retained) {
                    yggRelayPort=port
                    app.submarine.Diagnostics.info { "rtc added embedded Yggdrasil reserve candidate" }
                }
            } finally { if(port!=0 && !retained) closeYggCallRelay(call.id) }
        }
    }

    private fun send(kind: CallSignalKind,body: String = "",mid: String = "",line: Int = 0) {
        val s = mutable.value ?: return
        val turnStatus = turnStore.state.value
        val shareVk = turnStatus.sharesOnOffer(s.peer,kind,s.incoming)
        val invite = turnStatus.invite.takeIf { shareVk && it.revision>0 }
        val description=if(kind==CallSignalKind.OFFER) withStunHints(body) else body
        val mediaKey=transport.yggdrasil.localAddress()?.takeIf { !s.conferenceInvite }
        val payload=if(kind==CallSignalKind.OFFER || kind==CallSignalKind.ANSWER)
            withYggCallHint(description,mediaKey) else description
        runCatching { transport.signal(s.peer,CallSignal(callId = s.id,kind = kind,body = payload,mid = mid,line = line,turn=activeTurn.takeIf { shareVk },sharedInvite=invite)) }
            .onFailure { error ->
                app.submarine.Diagnostics.warning { "rtc enqueue failed kind=$kind type=${error.javaClass.simpleName} at=${error.stackTrace.firstOrNull()}" }
                if(kind == CallSignalKind.OFFER || kind == CallSignalKind.ANSWER) finish("Не удалось передать сигнал вызова",true)
            }
    }
    private fun receive(peer: String,signal: CallSignal) {
        if(!repo.state.value.callsEnabled) return
        app.submarine.Diagnostics.info { "rtc receive kind=${signal.kind} ageMs=${System.currentTimeMillis()-signal.createdAt} phase=${mutable.value?.phase} remoteSet=$remoteSet" }
        if(!validCallSignal(signal) || repo.state.value.peers.none { it.id == peer }) return
        signal.sharedInvite?.let { invitation -> scope.launch { repo.receiveVkInvite(peer,invitation) } }
        if(room?.receiveDisk(peer,signal)==true) return
        closedCalls.entries.removeIf { it.value < System.currentTimeMillis()-CALL_SIGNAL_TTL_MS }
        val closedKey = "$peer:${signal.callId}"
        if(signal.kind == CallSignalKind.END || signal.kind == CallSignalKind.BUSY) closedCalls[closedKey] = System.currentTimeMillis()
        val current = mutable.value
        earlyIce.removeAll { !validCallSignal(it.second) }
        if(signal.kind == CallSignalKind.ICE && (current == null || current.id != signal.callId || current.phase == CallPhase.ENDED)) {
            if(closedKey !in closedCalls && earlyIce.size < 128) earlyIce.add(peer to signal)
            return
        }
        if(signal.kind == CallSignalKind.OFFER) {
            val remaining=signal.createdAt+CALL_RING_TIMEOUT_MS-System.currentTimeMillis()
            if(closedKey in closedCalls || remaining<=0L) {
                scope.launch { recordMissed(CallLog(signal.callId,peer,true,signal.createdAt,0,MISSED_CALL)) }
                return
            }
            if(current != null && current.phase != CallPhase.ENDED) {
                if(current.id != signal.callId) {
                    closedCalls[closedKey] = System.currentTimeMillis()
                    scope.launch { recordMissed(CallLog(signal.callId,peer,true,signal.createdAt,0,MISSED_WHILE_BUSY)) }
                    runCatching { transport.signal(peer,CallSignal(callId = signal.callId,kind = CallSignalKind.BUSY)) }
                }
                return
            }
            if(current?.id == signal.callId) return
            earlyIce.filter { it.first == peer && it.second.callId == signal.callId }.forEach {
                pendingIce.add(IceCandidate(it.second.mid,it.second.line,it.second.body))
            }
            earlyIce.removeAll { it.first == peer && it.second.callId == signal.callId }
            activeTurn = signal.turn; remoteOffer = signal.body; offeredStun=readStunHints(signal.body)
            mutable.value = CallState(signal.callId,peer,CallPhase.INCOMING,true,detail = if(signal.conference) "Приглашение в групповой звонок" else "Входящий звонок",startedAt = signal.createdAt,conferenceInvite=signal.conference,videoRequest=!signal.conference && signal.body.lineSequence().any {it=="a=x-submarine-video-call:1"})
            timeout(signal.callId,remaining.coerceAtMost(CALL_RING_TIMEOUT_MS)); return
        }
        if(current == null || current.id != signal.callId || current.peer != peer || current.phase == CallPhase.ENDED || current.continuingWith != null) return
        when(signal.kind) {
            CallSignalKind.ANSWER -> if(!current.incoming && current.phase == CallPhase.OUTGOING) { waitingTone.stop(); mutable.value = current.copy(phase = CallPhase.CONNECTING,detail = "Устанавливаем соединение"); timeout(current.id,45_000); setRemote(SessionDescription(SessionDescription.Type.ANSWER,signal.body)) }
            CallSignalKind.ICE -> { val candidate = IceCandidate(signal.mid,signal.line,signal.body); if(remoteSet) { val accepted = pc?.addIceCandidate(candidate); app.submarine.Diagnostics.info { "rtc remote candidate accepted=$accepted" } } else if(pendingIce.size < 128) pendingIce.add(candidate) }
            CallSignalKind.END -> if (!continueConference()) finish("Звонок завершён",false)
            CallSignalKind.BUSY -> finish("Собеседник занят",false)
            else -> Unit
        }
    }

    private suspend fun recordMissed(log:CallLog) {
        if(repo.recordMissedCall(log)) (context.applicationContext as? app.submarine.SubmarineApp)
            ?.takeIf { it.repository===repo }?.incomingCalls?.postMissed(log)
    }

    private fun timeout(id:String,waitMillis:Long=CALL_RING_TIMEOUT_MS) {
        deadline?.cancel()
        deadline=scope.launch {
            delay(waitMillis)
            val current=mutable.value?.takeIf { it.id==id && it.phase!=CallPhase.ACTIVE } ?: return@launch
            val turnFailed=activeTurn!=null && current.phase==CallPhase.CONNECTING && current.connectedAt==0L
            val reason=if(turnFailed) "Не удалось установить голосовой канал через VK TURN."
                else "Нет ответа или недоступен канал связи"
            finish(reason,true,turnFailure=turnFailed)
        }
    }
    private fun pollStats(id: String) {
        if(stats?.isActive == true) return
        stats = scope.launch { while(isActive && mutable.value?.id == id) {
            val sampledConnection = activeConnection()
            sampledConnection?.getStats { report ->
                val (rtt,route)=selectedCallRoute(report)
                scope.launch { if(mutable.value?.id == id && mutable.value?.phase == CallPhase.ACTIVE && activeConnection() === sampledConnection) {
                    val milliseconds = rtt?.let { (it.toDouble()*1000).toLong() }
                    val mediaConnected=sampledConnection.iceConnectionState() in setOf(PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED)
                    val selectedYgg=mediaConnected && route?.remote?.port==yggRelayPort && route?.remote?.address==yggLocalMedia?.host
                    // Local ICE metadata can omit or report a different address for the same bridge.
                    val viaYgg=promotedLeg==null && yggRelayPort!=null && (selectedYgg || yggCallMediaActive(id))
                    mutable.value = mutable.value?.copy(rttMs=milliseconds,iceRoute=route.takeIf { repo.state.value.showCallRoute },
                        viaRelay=route?.let { it.local.type=="relay" || it.remote.type=="relay" }.takeIf { mediaConnected },viaYggdrasil=viaYgg)
                    val now = SystemClock.elapsedRealtime()
                    if(milliseconds != null && milliseconds >= 700) {
                        if(poorSince == 0L) poorSince = now
                        if(now-poorSince >= 6000 && (lastQualityCue == 0L || now-lastQualityCue >= 60000)) { lastQualityCue = now; scope.launch { app.submarine.ui.playCallCue() } }
                    } else poorSince = 0L
                } }
            }
            val extra=room?.additionalLeg
            if(extra!=null) {
                val online=extra.pc.iceConnectionState() in setOf(PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED)
                extra.pc.getStats { report ->
                    val route=selectedCallRoute(report).second
                    scope.launch {
                        val current=mutable.value
                        if(current?.id==id && current.phase==CallPhase.ACTIVE && current.member?.id==extra.peer && room?.additionalLeg===extra) {
                            val stillOnline=online && extra.pc.iceConnectionState() in setOf(PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED)
                            mutable.value=current.copy(memberOnline=stillOnline,memberViaRelay=route?.let { it.local.type=="relay" || it.remote.type=="relay" }.takeIf { stillOnline })
                        }
                    }
                }
            }
            delay(2000)
        } }
    }
    private fun setSpeaker(enabled: Boolean) {
        if(android.os.Build.VERSION.SDK_INT >= 31) {
            if(enabled) audio.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { audio.setCommunicationDevice(it) }
            else {
                audio.clearCommunicationDevice()
                val headset = audio.availableCommunicationDevices.firstOrNull { it.type in setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,android.media.AudioDeviceInfo.TYPE_USB_HEADSET) }
                (headset ?: audio.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE })?.let { audio.setCommunicationDevice(it) }
            }
        } else audio.isSpeakerphoneOn = enabled
        proximity.refresh()
    }
    fun invite(peer:String) {
        val s=mutable.value ?: return
        if(s.phase==CallPhase.ACTIVE && s.canInvite && !s.inviting && s.member==null) room?.invite(peer)
    }
    private fun notice(text:String) {
        android.widget.Toast.makeText(context,text,android.widget.Toast.LENGTH_SHORT).show()
    }
    private fun privateOutput():Boolean {
        val privateTypes=setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,android.media.AudioDeviceInfo.TYPE_USB_HEADSET)
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in privateTypes }
    }
    private fun protectEarpiece() {
        pendingVideoSpeaker?.cancel()
        val s=mutable.value ?: return
        if(s.speaker && speakerBeforeVideo==false) {
            speakerBeforeVideo=null
            setSpeaker(false)
            mutable.value=s.copy(speaker=false)
        }
    }

    private fun requestVideoSpeaker(callId:String) {
        if(!proximity.allowsAutomaticSpeaker || privateOutput()) return
        pendingVideoSpeaker?.cancel()
        pendingVideoSpeaker=scope.launch {
            // Let Android deliver a simultaneous near-ear event before changing the route.
            delay(250)
            val s=mutable.value ?: return@launch
            if(s.id!=callId || s.phase!=CallPhase.ACTIVE || (!s.localVideo && !s.remoteVideo) || s.speaker ||
                !proximity.allowsAutomaticSpeaker || privateOutput()) return@launch
            speakerBeforeVideo=false
            setSpeaker(true)
            mutable.value=s.copy(speaker=true)
        }
    }
    private fun changeVideo(local:Boolean,remote:Boolean) {
        val s=mutable.value ?: return
        var speaker=s.speaker
        if((local && !s.localVideo || remote && !s.remoteVideo && repo.state.value.incomingVideoSpeaker) && !speaker && !privateOutput()) {
            requestVideoSpeaker(s.id)
        }
        if(!local && !remote) {
            pendingVideoSpeaker?.cancel()
            speakerBeforeVideo?.let { if(it!=speaker) { speaker=it; setSpeaker(it) } }
            speakerBeforeVideo=null
        }
        if(s.phase==CallPhase.ACTIVE) proximity.start()
        mutable.value=s.copy(localVideo=local,remoteVideo=remote,speaker=speaker)
    }
    private fun setRemoteCamera(on:Boolean) {
        val s=mutable.value ?: return
        if(s.remoteVideo!=on) changeVideo(s.localVideo,on)
    }
    fun startCamera(callId:String) {
        val s=mutable.value ?: return
        val media=video ?: return
        if(s.id!=callId || s.phase!=CallPhase.ACTIVE || !s.videoAvailable || s.localVideo ||
            ContextCompat.checkSelfPermission(context,Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) return
        fun cameraFailed() { scope.launch { if(video===media && mutable.value?.localVideo==true) { stopCamera(); notice("Камера недоступна") } } }
        try {
            val front=media.start(object:CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(error:String)=cameraFailed()
                override fun onCameraDisconnected()=cameraFailed()
                override fun onCameraFreezed(error:String)=cameraFailed()
                override fun onCameraOpening(name:String) {}
                override fun onFirstFrameAvailable() {}
                override fun onCameraClosed() {}
            })
            if(control?.send(org.json.JSONObject().put("t","camera").put("on",true))!=true) { media.stop(); notice("Канал управления недоступен"); return }
            changeVideo(true,s.remoteVideo)
            mutable.value=mutable.value?.copy(frontCamera=front)
        } catch(_:Exception) { media.stop(); notice("Не удалось включить камеру") }
    }
    fun stopCamera() {
        val s=mutable.value ?: return
        if(!s.localVideo) return
        video?.stop(); control?.send(org.json.JSONObject().put("t","camera").put("on",false))
        if(cameraRetainedForFloatingCall) floatingCameraMode?.invoke(s.id,false)
        cameraRetainedForFloatingCall = false
        changeVideo(false,s.remoteVideo)
    }
    internal fun keepCameraForFloatingCall(callId: String) {
        if(state.value?.let { it.id==callId && it.phase==CallPhase.ACTIVE && it.localVideo } == true && !cameraRetainedForFloatingCall)
            cameraRetainedForFloatingCall = floatingCameraMode?.invoke(callId,true) == true
    }
    fun switchCamera() {
        val media=video ?: return
        media.switch(object:CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(front:Boolean) { scope.launch { if(video===media) mutable.value=mutable.value?.copy(frontCamera=front) } }
            override fun onCameraSwitchError(error:String) { scope.launch { notice("Не удалось переключить камеру") } }
        })
    }
    fun toggleRecording() {
        val call=mutable.value ?: return
        if(call.phase!=CallPhase.ACTIVE) return
        if(recorder!=null) {
            recorder?.stop(); recorder=null
            mutable.value=call.copy(recording=false)
            return
        }
        if(!repo.state.value.callRecordingEnabled) return
        lateinit var session:CallRecording
        session=CallRecording(context) { ok -> scope.launch {
            if(recorder===session) recorder=null
            android.widget.Toast.makeText(context,if(ok) "Запись сохранена в Music/Submarine" else "Не удалось сохранить запись",android.widget.Toast.LENGTH_LONG).show()
            mutable.value?.takeIf { it.id==call.id && recorder==null }?.let { mutable.value=it.copy(recording=false) }
        } }
        recorder=session
        mutable.value=call.copy(recording=true)
        session.start()
    }
    fun toggleMute() { val s = mutable.value ?: return; if(s.phase != CallPhase.ACTIVE) return; track?.setEnabled(s.muted); mutable.value = s.copy(muted = !s.muted) }
    fun toggleSpeaker() { val s = mutable.value ?: return; if(s.phase != CallPhase.ACTIVE) return; pendingVideoSpeaker?.cancel(); speakerBeforeVideo=null; setSpeaker(!s.speaker); mutable.value = s.copy(speaker = !s.speaker) }
    private fun continueConference(): Boolean {
        val call = mutable.value ?: return false
        val currentRoom = room ?: return false
        val remaining = currentRoom.continueWithoutPrimary() ?: return false
        val survivor = currentRoom.promoteSurvivor() ?: return false
        stopCamera()
        setRemoteCamera(false)
        val current = mutable.value ?: call
        mutable.value = current.copy(phase=CallPhase.ACTIVE, continuingWith=remaining,
            member=null, inviting=false, canInvite=false, videoAvailable=false, rttMs=null, iceRoute=null, viaRelay=null,viaYggdrasil=false,memberOnline=false,memberViaRelay=null,
            detail="Защищённый голосовой канал")
        deadline?.cancel()
        stats?.cancel()
        stats=null
        transport.discardCall(call.peer,call.id)
        closeActiveConnection()
        peerVideo = false
        poorSince = 0
        survivor.stopRelayedSignaling()
        promotedLeg = survivor
        control = survivor.control
        survivor.control.received = { data -> receiveControl(call.id,data,survivor.supportsVideo) }
        survivor.onFailure = { if(promotedLeg===survivor && !continueConference()) finish("Звонок завершён",false) }
        pollStats(call.id)
        scope.launch {
            repeat(4) { attempt ->
                if(promotedLeg!==survivor || mutable.value?.phase!=CallPhase.ACTIVE || attempt>0 && mutable.value?.canInvite==true) return@launch
                hello(survivor.supportsVideo,true)
                delay(1500)
            }
        }
        return true
    }

    private fun closeActiveConnection() {
        yggRelayJob?.cancel()
        yggRelayJob=null
        if(yggRelayPort!=null) mutable.value?.id?.let(::closeYggCallRelay)
        yggRelayPort=null
        remoteYggKey=null
        yggLocalMedia=null
        val leg = promotedLeg
        if (leg != null) {
            promotedLeg = null
            leg.close()
        } else {
            control?.close()
            pc?.close()
            pc?.dispose()
        }
        control = null
        pc = null
    }

    fun end() = finish("Звонок завершён",true)
    fun dismiss() { if(mutable.value?.phase == CallPhase.ENDED) { dismissJob?.cancel(); mutable.value = null } }
    private fun finish(reason: String,notify: Boolean,turnFailure: Boolean=false) {
        val s = mutable.value ?: return
        if(s.phase == CallPhase.ENDED) return
        app.submarine.Diagnostics.info { "rtc finish phase=${s.phase} reason=$reason" }
        waitingTone.stop()
        pendingVideoSpeaker?.cancel()
        proximity.stop()
        if(s.phase != CallPhase.PERMISSION) scope.launch { app.submarine.ui.playCallCue(false) }
        poorSince = 0; lastQualityCue = 0
        closedCalls["${s.peer}:${s.id}"] = System.currentTimeMillis()
        recorder?.stop(); recorder=null
        transport.discardCall(s.peer,s.id)
        if(s.connectedAt==0L) transport.disk?.cancelPendingInternetAfterCall(s.peer)
        if (notify) room?.notifyDeparture(includePrimary = promotedLeg!=null)
        if(notify && s.continuingWith==null && (s.phase != CallPhase.PERMISSION || s.incoming)) send(CallSignalKind.END)
        deadline?.cancel(); stats?.cancel(); stats = null
        room?.close(); room=null
        closeActiveConnection()
        peerVideo=false; speakerBeforeVideo=null
        cameraRetainedForFloatingCall=false
        video?.release(); video=null; track?.dispose(); track = null; source?.dispose(); source = null
        pendingIce.clear(); localIce.clear(); localAnnounced = false; remoteSet = false; remoteOffer = null; activeTurn=null
        releaseAudioRoute()
        serviceStart?.takeIf { it.first==s.id }?.second?.complete(false)
        if(foregroundCallId==s.id) {
            foregroundCallId=null
            context.stopService(Intent(context,CallService::class.java))
        }
        val result = if(s.connectedAt > 0) reason else when {
            reason == "Звонок завершён" && notify && s.incoming -> "Входящий вызов отклонён"
            reason == "Звонок завершён" && notify -> "Исходящий вызов отменён"
            reason == "Звонок завершён" && s.incoming -> MISSED_CALL
            reason == "Звонок завершён" -> "Собеседник завершил вызов"
            s.incoming && reason == "Нет ответа или недоступен канал связи" -> MISSED_CALL
            else -> reason
        }
        mutable.value = s.copy(phase = CallPhase.ENDED,detail = result,turnFailure=turnFailure,verificationPage=null,authorizationAttempt=null,awaitingVk=false,needsVkSetup=false,needsVkLogin=false)
        dismissJob?.cancel()
        dismissJob = if(turnFailure) null else scope.launch {
            delay(3350)
            if(mutable.value?.id == s.id && mutable.value?.phase == CallPhase.ENDED) mutable.value = null
        }
        scope.launch {
            runCatching {
                val log=CallLog(s.id,s.peer,s.incoming,s.startedAt,
                    if(s.connectedAt>0) (SystemClock.elapsedRealtime()-s.connectedAt)/1000 else 0,result,s.connectedAt>0)
                if(result==MISSED_CALL) recordMissed(log) else repo.recordCall(log)
            }
        }
    }
}

