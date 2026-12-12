package com.wavelink.ui

data class PeerUiItem(
    val name: String,
    val shortIdHex: String,
    val batteryPercent: Int,
    val roleLabel: String
)

data class MeshDashboardState(
    val peers: List<PeerUiItem>,
    val relayCacheMb: Double
)
