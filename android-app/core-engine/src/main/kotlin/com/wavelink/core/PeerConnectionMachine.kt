package com.wavelink.core
enum class PeerConnectionState { DISCOVERED, CONNECTING, CONNECTED, AUTHENTICATING, TRUSTED, DISCONNECTING, DISCONNECTED, FAILED }
data class PeerConnectionSnapshot(val peerId:String,val displayName:String,val state:PeerConnectionState,val revision:Long=0,val failureReason:String?=null) {
 val isTransportConnected get() = state in setOf(PeerConnectionState.CONNECTED,PeerConnectionState.AUTHENTICATING,PeerConnectionState.TRUSTED,PeerConnectionState.DISCONNECTING)
 val isAuthenticated get() = state==PeerConnectionState.TRUSTED
}
sealed interface PeerConnectionEvent {
 data object BeginConnection:PeerConnectionEvent
 data object TransportConnected:PeerConnectionEvent
 data object BeginAuthentication:PeerConnectionEvent
 data object AuthenticationSucceeded:PeerConnectionEvent
 data class AuthenticationFailed(val reason:String):PeerConnectionEvent
 data object BeginDisconnect:PeerConnectionEvent
 data class ConnectionLost(val reason:String?=null):PeerConnectionEvent
 data class Failed(val reason:String):PeerConnectionEvent
 data object DiscoveredAgain:PeerConnectionEvent
}
data class PeerTransitionResult(val accepted:Boolean,val snapshot:PeerConnectionSnapshot,val reason:String?=null)
class PeerConnectionMachine {
 private val peers=LinkedHashMap<String,PeerConnectionSnapshot>()
 @Synchronized fun discover(peerId:String,displayName:String):PeerConnectionSnapshot {
  require(peerId.isNotBlank())
  val old=peers[peerId]
  val next=if(old==null) PeerConnectionSnapshot(peerId,displayName.ifBlank{peerId},PeerConnectionState.DISCOVERED) else old.copy(displayName=displayName.ifBlank{old.displayName})
  peers[peerId]=next; return next
 }
 @Synchronized fun apply(peerId:String,event:PeerConnectionEvent):PeerTransitionResult {
  val old=peers[peerId] ?: return PeerTransitionResult(false,PeerConnectionSnapshot(peerId,peerId,PeerConnectionState.FAILED,failureReason="Peer has not been discovered"),"Peer has not been discovered")
  val next=transition(old.state,event) ?: return PeerTransitionResult(false,old,"Invalid event for current peer state")
  val reason=when(event){is PeerConnectionEvent.AuthenticationFailed->event.reason;is PeerConnectionEvent.ConnectionLost->event.reason;is PeerConnectionEvent.Failed->event.reason;else->null}
  val updated=old.copy(state=next,revision=old.revision+1,failureReason=reason); peers[peerId]=updated
  return PeerTransitionResult(true,updated)
 }
 @Synchronized fun get(peerId:String)=peers[peerId]
 @Synchronized fun all()=peers.values.toList()
 @Synchronized fun remove(peerId:String)=peers.remove(peerId)!=null
 private fun transition(s:PeerConnectionState,e:PeerConnectionEvent):PeerConnectionState?=when(e){
  PeerConnectionEvent.BeginConnection->if(s in setOf(PeerConnectionState.DISCOVERED,PeerConnectionState.DISCONNECTED,PeerConnectionState.FAILED)) PeerConnectionState.CONNECTING else null
  PeerConnectionEvent.TransportConnected->if(s==PeerConnectionState.CONNECTING) PeerConnectionState.CONNECTED else null
  PeerConnectionEvent.BeginAuthentication->if(s==PeerConnectionState.CONNECTED) PeerConnectionState.AUTHENTICATING else null
  PeerConnectionEvent.AuthenticationSucceeded->if(s==PeerConnectionState.AUTHENTICATING) PeerConnectionState.TRUSTED else null
  is PeerConnectionEvent.AuthenticationFailed->if(s==PeerConnectionState.AUTHENTICATING) PeerConnectionState.FAILED else null
  PeerConnectionEvent.BeginDisconnect->if(s in setOf(PeerConnectionState.CONNECTED,PeerConnectionState.AUTHENTICATING,PeerConnectionState.TRUSTED)) PeerConnectionState.DISCONNECTING else null
  is PeerConnectionEvent.ConnectionLost->if(s in setOf(PeerConnectionState.CONNECTING,PeerConnectionState.CONNECTED,PeerConnectionState.AUTHENTICATING,PeerConnectionState.TRUSTED,PeerConnectionState.DISCONNECTING)) PeerConnectionState.DISCONNECTED else null
  is PeerConnectionEvent.Failed->if(s in setOf(PeerConnectionState.CONNECTING,PeerConnectionState.CONNECTED,PeerConnectionState.AUTHENTICATING,PeerConnectionState.TRUSTED,PeerConnectionState.DISCONNECTING)) PeerConnectionState.FAILED else null
  PeerConnectionEvent.DiscoveredAgain->if(s in setOf(PeerConnectionState.DISCONNECTED,PeerConnectionState.FAILED)) PeerConnectionState.DISCOVERED else null
 }
}