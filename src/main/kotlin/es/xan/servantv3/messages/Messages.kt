package es.xan.servantv3.messages

import io.vertx.core.json.JsonObject
import java.time.LocalTime

/**
 * Actions Messages
 */

data class ServantEvent(var event: Event, var data : Object)

data class Recording(var time: Integer, var code: String)

data class Recorded(var filepath: String, var code: String)

/**
 * Message used to send a text to a user through gtalk
 */
data class TextMessage(var user: String, var message: String)

data class VideoMessage(var user: String, var message: String, var filepath: String)

/**
 * Triggers a phone call, see HomeVerticle.Actions.PHONE_CALL. text is optional: when present,
 * it's written to a temporary file and that file's path is passed as an argument to the call
 * script, so it can use the text however it needs to (e.g. text-to-speech) once it's updated to
 * expect it.
 */
data class PhoneCallRequest(var text: String? = null)

/**
 * Message used to send a generic file attachment (document) to a user through Telegram
 */
data class DocumentMessage(var user: String, var message: String, var filepath: String)

/**
 * Message for reply
 */
data class JiraMessage(var agent: String, var issueNumber: Int, var message: String)

/**
 * like textmessage but using the default user defined in the configuration file
 */
data class TextMessageToTheBoss(var message: String)

/**
 * Information required to open a chat
 */
data class OpenChat(var user: String)


/**
 * Sensor information
 */
data  class Sensor(var sensor: String)

/**
 * Identifies a past shopping list by its date (format yyyyMMddHHmmss), as returned by
 * ShoppingListVerticle.Actions.GET_HISTORY
 */
data class ShoppingListDateRequest(var date: String)

/**
 * Identifies a Hacker News discussion thread (numeric HN item id) whose comments should be
 * summarized, see ProductivityVerticle.Actions.SUMMARIZE_HN_COMMENTS
 */
data class HNSummaryRequest(var itemId: String)

/**
 * Filters/sort/pagination for searching productivity_hn, see ProductivityVerticle.Actions.SEARCH_ITEMS.
 * dateFrom/dateTo are in the same yyyyMMdd format as the `date` column. titleContains is a
 * case-insensitive substring match against the story's title (e.g. "astra" matches a title
 * containing "Astra" anywhere), combinable with the date range/tag filters. sortBy is "date" or
 * "comments"; sortDir is "asc" or "desc".
 */
data class HNSearchRequest @JvmOverloads constructor(
    var dateFrom: String? = null,
    var dateTo: String? = null,
    var tag: String? = null,
    var titleContains: String? = null,
    var sortBy: String = "date",
    var sortDir: String = "desc",
    var page: Int = 1,
    var pageSize: Int = 20
)

/**
 * Sets how interesting (0-10) a HN item is, see ProductivityVerticle.Actions.SET_IMPORTANCE
 */
data class HNImportanceRequest(var itemId: String, var interesting: Int)

/**
 * Published (as an Event, not sent directly) once an on-demand HN comment summary has been
 * generated or fetched from cache for a REQUEST_SUMMARY_ASYNC call, so HomeVerticle can notify
 * the masters without ProductivityVerticle knowing anything about Telegram.
 */
data class HNSummaryReady(var title: String, var summary: String)

/**
 * Switches a Matter device (looked up by name against MatterVerticle's config) on or off.
 * newStatus is "on" or "off". See MatterVerticle.Actions.SWITCH_DEVICE.
 */
data class MatterSwitchRequest(var deviceName: String, var newStatus: String)

/**
 * Reads the last known on/off state of a Matter device by name. See
 * MatterVerticle.Actions.GET_DEVICE_STATUS.
 */
data class MatterDeviceRequest(var deviceName: String)

/**
 * A raw fact: this Matter Switch-cluster button was pressed (an InitialPress node_event, see
 * MatterVerticle.handleNodeEvent). Published regardless of whether anything is configured to
 * react to it. See Events.MATTER_SWITCH_TRIGGERED and MatterVerticle.matter_switch_triggered.
 */
data class MatterTrigger(var nodeId: Long, var endpointId: Int, var clusterId: Long)


/**
 *
 */
data class MCPMessage(var sessionId: String, var message: JsonObject)

/**
 * Updates the state of a component
 */ 
data class UpdateState(var newStatus: String)

/**
 * Configures a dynamic property of a verticle
 */
data class Configure(var field: String, var value: String)

/**
 * Sends a message to the boss that may be answered back from Telegram. [attachmentPath], when
 * present, is a file already reachable by the Servant process that gets attached to the Telegram
 * message (see BossMessageVerticle).
 */
/**
 * expectsResponse: whether the caller wants to know how long the boss might take to answer (see
 * BossMessageVerticle.send_message/computeWaitMinutes). It's purely informational - every message
 * is already picked up the same way if the boss replies, whether or not this is set.
 */
data class SendBossMessageRequest(var text: String, var attachmentPath: String? = null, var expectsResponse: Boolean = false)

/**
 * Looks up a message previously sent with SendBossMessageRequest, to check whether (and how) the
 * boss has answered it.
 */
data class GetBossMessageRequest(var id: Long)

/**
 * DTOs
 */

data class HourlyInfo(var time: LocalTime, var weather: String, var weatherId: String?, var temperature: Integer, var price: Float)

data class VersionInfo(var filename: String, var tagName: String, var url: String)

data class Event(var name: String, var status: String, var timestamp: Long)

data class Person(var name: String, var inHome: Boolean)
data class Room(var name: String)

data class HNData(val url:String, val name:String, val commentsCounter: Int, val commentsUrl: String, val tags: String, val date: String, val times: Int)

enum class DeviceStatus {
	UP,
	UNKNOWN,
	DOWN,
	QUARANTINE,
	NEW,

}

enum class DeviceSecurity {
	SECURE,
	INSECURE,
	UNKNOWN
}

data class Agent(var name: String)
data class Chatbot(var user: String, var message: String)
data class Executed(var message: String)

data class Device(var user: String, var mac: String, var status: DeviceStatus, var security: DeviceSecurity, var firstTimestamp : Long, var lastTimestamp: Long)

/**
 * Events Messages
 */
data class NewStatus(var status: String)

data class Power(var power: Float)

data class ParrotMessageReceived(var user: String, var message: String)

/**
 * A live-location ping from Telegram (the first fix, or any of the periodic updates while the
 * user keeps sharing their live location). See CommunicationListener.onLocation and
 * Events.PARROT_LOCATION_RECEIVED.
 */
data class LocationReceived(var user: String, var lat: Double, var lon: Double)

data class MqttMsg(val topic : String, val payload: JsonObject)

data class EventWrapper(val event : String, val body: Object)

/**
 * POJOS
 */
data class Temperature(var room: String, var temperature: Float, var timestamp: Long)

data class Cost(var price: Float, var timestamp: Long)


data class Knowledge(var _what: String, var _who: String, var _when: String, var _how: String, var _where: String, var _why: String, var _whose: String)


data class Query(var limit: Int, var sort: Map<String,Any>, var filter: Map<String,Any>, var fields: Map<String,Any>)
data class Aggregation(var aggregationPipelineAsString: String)
