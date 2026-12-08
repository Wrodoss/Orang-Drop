package app.orangedrop.core

enum class ServerPhase { STOPPED, STARTING, RUNNING }

enum class StopReason { USER, IDLE_TIMEOUT, NETWORK_LOST, ERROR }

data class ServerStatus(
    val phase: ServerPhase = ServerPhase.STOPPED,
    val host: String? = null,
    val port: Int? = null,
    /** Short address to type by hand, e.g. http://192.168.1.23:8080 */
    val url: String? = null,
    /** Full link with the join token, meant for the QR code. */
    val joinUrl: String? = null,
    val pin: String? = null,
    val connectedDevices: Int = 0,
    /** Who is connected right now; the host can disconnect any of them. */
    val sessions: List<ConnectedDevice> = emptyList(),
    val lastStopReason: StopReason? = null,
)

sealed class ServerStartException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NoNetwork : ServerStartException("No private Wi-Fi/Ethernet address found")
    class PortInUse(val port: Int) : ServerStartException("Port $port is already in use")
    class Failed(cause: Throwable) : ServerStartException("Server failed to start", cause)
}
