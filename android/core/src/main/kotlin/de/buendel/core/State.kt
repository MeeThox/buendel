package de.buendel.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/** Was ein Gerät den anderen über sich erzählt. */
@Serializable
data class NodeInfo(
    val id: String,
    val name: String,
    val chip: String,
    val kind: String = "phone",
    val engine: String,
    val ramTotal: Long,
    val ramFree: Long,
    val budget: Long,
    val diskFree: Long,
    val battery: Int,
    val charging: Boolean,
    val thermal: Int,
    val models: List<String>,
    val downloads: List<DownloadInfo>,
    val job: JobInfo? = null,
    val session: SessionInfo? = null,
    val card: CardInfo? = null,
    /** Nur bei Geräten, die Bilder rechnen können. */
    val studio: StudioInfo? = null,
    /** Wahr ab 2.7. Vorher konnte ein Gerät noch kein Team leiten. */
    val leads: Boolean = false,
    /** Das Modell, das der Nutzer diesem Gerät im Team gegeben hat. Null heißt: das passendste. */
    val team: String? = null,
    /** So viele Token pro Sekunde hat dieses Gerät mit einem Modell geschrieben. */
    val speeds: Map<String, Double> = emptyMap(),
) {
    val slot get() = Slot(id, budget, fast = kind == "pc", free = ramFree, card = card?.room ?: 0)
}

/** Die Grafikkarte eines PCs. [room] ist der Speicher, den sie zum Arbeitsspeicher dazugibt. */
@Serializable
data class CardInfo(val name: String, val room: Long)

enum class Phase { STARTING, READY, FAILED }
enum class Mode { TEAM, SPLIT }

/** Was ein Gerät gerade für den Chef tut. */
@Serializable
data class JobInfo(
    val session: String,
    val chief: String,
    val mode: Mode,
    val phase: Phase,
    val step: String = "",
    val error: String? = null,
    /** Im Team hat jedes Gerät sein eigenes Modell. */
    val model: String? = null,
)

/** Ein laufendes Bündel, beschrieben vom Chef. */
@Serializable
data class SessionInfo(
    val id: String,
    val chief: String,
    val mode: Mode,
    val modelId: String,
    val phase: Phase = Phase.STARTING,
    val step: String = "",
    /** 0 bis 1, solange ein Fortschritt bekannt ist. */
    val progress: Double? = null,
    val layers: Int = 0,
    /** So viele Token überblickt das Modell auf einmal. */
    val context: Int = Planner.CONTEXT,
    val members: List<Member> = emptyList(),
    /** Wahr, wenn jedes Gerät gleich viel tragen soll, auch wenn der PC allein reichen würde. */
    val even: Boolean = false,
    /** Geräte, die beim Verteilen da waren, aber nicht gebraucht wurden. */
    val spare: List<String> = emptyList(),
    val error: String? = null,
)

@Serializable
data class Member(
    val id: String,
    val name: String,
    val phase: Phase = Phase.STARTING,
    val step: String = "",
    val from: Int = 0,
    val until: Int = 0,
    /** Laut Plan. */
    val bytes: Long = 0,
    /** Von der Engine gemeldet, sobald die Schichten wirklich dort liegen. */
    val loaded: Long = 0,
    /** So viel davon liegt auf der Grafikkarte. */
    val card: Long = 0,
    /** Nur im Team. */
    val model: String? = null,
)

@Serializable
data class PeerView(
    val id: String,
    val name: String,
    val address: String,
    val online: Boolean,
    /** Falsch, wenn dort eine andere Fassung der App läuft. */
    val compatible: Boolean = true,
    val info: NodeInfo? = null,
)

@Serializable
data class ModelView(
    val id: String,
    val name: String,
    val maker: String,
    val params: String,
    val bytes: Long,
    val note: String,
    val installed: Boolean,
    val fit: Fit,
    /** Passt auf dieses Gerät allein. */
    val alone: Boolean,
    /** So viel Arbeitsspeicher fehlt dem Bündel. */
    val missing: Long,
    val recommended: Boolean,
    val download: DownloadInfo? = null,
    /** So viele Bytes liegen von einem unterbrochenen Download schon hier. */
    val partial: Long = 0,
)

/** Was ein Gerät im Team tut oder täte. */
@Serializable
data class TeamPart(
    val id: String,
    /** Null, solange es noch kein Modell hat, das passt. */
    val model: String?,
    /** Wahr, wenn der Nutzer es so gewählt hat. */
    val chosen: Boolean,
    val best: String?,
    val fits: List<String>,
)

/** [leader] ist das Gerät, das ein Team leiten würde. */
@Serializable
data class TeamView(val leader: String?, val parts: List<TeamPart>)

@Serializable
data class CardView(val name: String, val enabled: Boolean)

@Serializable
data class PcAccess(val enabled: Boolean, val pin: String = "", val apiKey: String = "")

/** Alles, was die Oberfläche zeigt. */
@Serializable
data class UiState(
    val self: NodeInfo,
    val local: Boolean,
    val code: String? = null,
    val address: String? = null,
    val peers: List<PeerView>,
    /** Geräte im Netz, die nicht zu diesem Bündel gehören. */
    val nearby: List<String>,
    val session: SessionInfo? = null,
    val models: List<ModelView>,
    val studio: StudioView,
    val team: TeamView,
    val pc: PcAccess? = null,
    val card: CardView? = null,
    val update: UpdateInfo? = null,
    val share: Int,
    val cacheBytes: Long,
)

@Serializable
data class Message(val role: String, val content: String)

@Serializable
data class AskRequest(
    val messages: List<Message>,
    val think: Boolean = false,
    /** Wahr, wenn der Fragende die Ereignisse step, plan und task kennt. */
    val modern: Boolean = false,
)

/** Was beim Antworten an die Oberfläche fließt. */
@Serializable
data class ChatEvent(
    /** members, step, plan, task, draft, draft-done, thought, text, done oder error */
    val type: String,
    val text: String? = null,
    val member: String? = null,
    val members: List<Member>? = null,
    val tokens: Int? = null,
    val perSecond: Double? = null,
    /** Die Titel der Aufgaben im Plan. */
    val tasks: List<String>? = null,
    /** Zu welcher Aufgabe das Ereignis gehört, ab 0 gezählt. */
    val task: Int? = null,
)

@Serializable
data class Config(
    val id: String = randomToken(8),
    val name: String = "",
    val code: String? = null,
    /** Anteil des Arbeitsspeichers in Prozent, den das Bündel benutzen darf. */
    val share: Int = 60,
    /** Wahr, wenn eine Grafikkarte mitrechnen darf. */
    val card: Boolean = true,
    val pcAccess: Boolean = false,
    /** Startet von selbst, wenn ein anderes Programm fragt und noch nichts läuft. */
    val lastModel: String? = null,
    /** Das Modell für die Arbeit im Team. Null heißt: das passendste. */
    val team: String? = null,
    val speeds: Map<String, Double> = emptyMap(),
    val apiKey: String = randomToken(16),
    /** Zuletzt bekannte Adressen: Kennung zu "host:port". */
    val known: Map<String, String> = emptyMap(),
)
