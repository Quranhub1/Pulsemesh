package com.wavelink.core
interface PeerTransport { suspend fun connect(peerId:String); suspend fun disconnect(peerId:String) }
interface PeerAuthenticator { suspend fun authenticate(peerId:String) }
sealed interface CoreConnectionResult {
 data class Connected(val peer:PeerConnectionSnapshot):CoreConnectionResult
 data class Rejected(val peer:PeerConnectionSnapshot,val reason:String):CoreConnectionResult
}
class PulsemeshCore(private val transport:PeerTransport,private val authenticator:PeerAuthenticator,val peers:PeerConnectionMachine=PeerConnectionMachine()) {
 fun onPeerDiscovered(peerId:String,displayName:String)=peers.discover(peerId,displayName)
 suspend fun connectAndAuthenticate(peerId:String):CoreConnectionResult {
  val start=peers.apply(peerId,PeerConnectionEvent.BeginConnection)
  if(!start.accepted)return CoreConnectionResult.Rejected(start.snapshot,start.reason?:"Connection could not start")
  return try {
   transport.connect(peerId)
   val connected=peers.apply(peerId,PeerConnectionEvent.TransportConnected)
   if(!connected.accepted){transport.disconnect(peerId);return CoreConnectionResult.Rejected(connected.snapshot,connected.reason?:"Transport state rejected")}
   val auth=peers.apply(peerId,PeerConnectionEvent.BeginAuthentication)
   if(!auth.accepted){transport.disconnect(peerId);return CoreConnectionResult.Rejected(auth.snapshot,auth.reason?:"Authentication could not start")}
   authenticator.authenticate(peerId)
   val trusted=peers.apply(peerId,PeerConnectionEvent.AuthenticationSucceeded)
   if(trusted.accepted)CoreConnectionResult.Connected(trusted.snapshot) else {transport.disconnect(peerId);CoreConnectionResult.Rejected(trusted.snapshot,trusted.reason?:"Trust transition rejected")}
  }catch(error:Exception){
   val reason=error.message?:error.javaClass.simpleName
   peers.apply(peerId,PeerConnectionEvent.Failed(reason));runCatching{transport.disconnect(peerId)}
   CoreConnectionResult.Rejected(peers.get(peerId)?:start.snapshot,reason)
  }
 }
 suspend fun disconnect(peerId:String):Boolean {
  val current=peers.get(peerId)?:return false
  if(!current.isTransportConnected||!peers.apply(peerId,PeerConnectionEvent.BeginDisconnect).accepted)return false
  return try{transport.disconnect(peerId);peers.apply(peerId,PeerConnectionEvent.ConnectionLost());true}catch(error:Exception){peers.apply(peerId,PeerConnectionEvent.Failed(error.message?:error.javaClass.simpleName));false}
 }
}