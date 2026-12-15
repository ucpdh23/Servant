package es.xan.servantv3.webservice

import es.xan.servantv3.Constant
import es.xan.servantv3.boss.BossMessageVerticle
import es.xan.servantv3.messages.GetBossMessageRequest
import es.xan.servantv3.messages.SendBossMessageRequest
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.FileUpload
import io.vertx.ext.web.Router
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files

/**
 * POST /notify/boss
 *
 * Two ways to call it:
 *  - multipart/form-data: a "text" form field, and optionally a file part carrying the attachment
 *    itself - the server stores it and uses that stored copy for Telegram.
 *  - application/json: {"text": "...", "attachmentPath": "..."} -- attachmentPath is optional, and
 *    must be a file already reachable by the Servant process (e.g. written there by the calling
 *    skill/agent). Kept for callers that already have the file on the same host/volume.
 *
 * Sends the text (and, if present, the attachment) to the boss through Telegram and stores it, so
 * the answer the boss gives back from Telegram can later be retrieved. The response carries the
 * id to poll with GET /message/:id.
 *
 * GET /message/:id
 *
 * Returns the current state of a message sent through POST /notify/boss: whether it has been
 * answered, the answer's text (transcribed automatically if the boss replied with a voice message),
 * who answered and when.
 *
 * GET /notify/boss/help
 *
 * Returns this same documentation as plain text, so a skill/agent can discover how to use the
 * endpoints above without needing it pasted in beforehand.
 */
class NotifyController constructor(override val router: Router, var publisher: WebServerVerticle) : Controller({

	val log = LoggerFactory.getLogger(NotifyController::class.java.name)

	val help = """
		# Notify boss

		Send a message to the boss through Telegram and, optionally, read back the answer the boss gave.

		## POST /notify/boss

		Two ways to call it - pick whichever fits where the file currently lives:

		1) multipart/form-data (attach the file to the request itself; the server stores it and uses
		   that stored copy): a "text" form field plus the file as a file part (any field name works,
		   only the first file part is used). The server saves it under its own uploads directory and
		   uses that path from then on - the caller doesn't need to know or manage server-side paths.
		   expectsResponse (see below) is also a form field here, as the literal string "true"/"false".

		2) application/json (the file is already reachable by the Servant process, e.g. same host or a
		   shared volume):
		     text            (string, required)  message to send to the boss.
		     attachmentPath  (string, optional)   absolute path of a file already reachable by the
		                                          Servant process.
		     expectsResponse (boolean, optional)  whether the caller expects/needs an answer. Default
		                                          false. See below for what it changes.

		In both cases, any file type is supported (PDF, image, etc.), not just video, and the
		attachment is optional - omit it to send a plain text message.

		expectsResponse doesn't change whether an answer is picked up - the boss's reply is always
		recorded the same way, whatever this was set to when the message was sent. Setting it to true
		only adds, to this endpoint's response, how long the caller might reasonably wait before
		giving up polling: currently a fixed 5 minutes (a future iteration may vary this by condition,
		e.g. time of day); the response's "message" is also extended to say so in plain text.

		Response (200), expectsResponse omitted/false:
		  {"success": true, "id": "42", "message": "Consulta GET /message/42..."}
		Response (200), expectsResponse true:
		  {"success": true, "id": "42", "waitMinutes": 5,
		   "message": "Consulta GET /message/42... El usuario puede tardar hasta 5 minutos en responder."}
		Keep 'id' to poll for the answer. Errors look like {"success": false, "message": "..."}.

		## GET /message/:id

		Response (200):
		{
		  "success": true,
		  "data": {
		    "id": 42,
		    "text": "...",
		    "attachmentPath": "...",
		    "expectsResponse": true,
		    "sentAt": 1764866123000,
		    "answered": true,
		    "answer": "si, adelante",
		    "answeredAt": 1764866210000,
		    "answeredBy": "boss"
		  }
		}

		- answered: false until the boss replies; poll until it flips to true.
		- answer: the boss's reply as plain text. If the boss replied with a voice message, this is the
		  automatic transcription of it, not the audio itself.
		- answeredAt / answeredBy: when/who answered; both null while answered is false.

		If 'id' doesn't exist, the response is 404 with {"success": false, "message": "..."}.

		## Notes / limitations

		- The boss must answer by *replying* (Telegram "reply to") to the message Servant sent; a
		  plain, unrelated message in the chat is not picked up as an answer to a specific question.
		- There's no timeout: a message stays answered=false forever until the boss replies. If the
		  caller needs a timeout, it should poll GET /message/:id and give up after its own deadline.
	""".trimIndent()

	/**
	 * Vert.x's BodyHandler already saved the upload under its uploads directory with a generated
	 * name; this renames it alongside, prefixed/timestamped so repeat uploads don't collide, and
	 * keeping the original file name (sanitized to just its base name, to avoid path traversal via
	 * a crafted multipart file name) so Telegram shows a sensible name/extension for it.
	 */
	fun storeUploadedFile(upload: FileUpload): String {
		val safeName = File(upload.fileName() ?: "").name.ifBlank { "attachment" }
		val uploaded = File(upload.uploadedFileName())
		val target = File(uploaded.parentFile, "notify_${System.currentTimeMillis()}_$safeName")

		Files.move(uploaded.toPath(), target.toPath())

		return target.absolutePath
	}

	get("/notify/boss/help").handler { context ->
		context.response().apply {
			setStatusCode(200)
			putHeader("Content-Type", "text/plain; charset=utf-8")
			end(help)
		}
	}

	post("/notify/boss").handler { context ->
		try {
			val contentType = context.request().getHeader("Content-Type") ?: ""

			val text: String?
			val attachmentPath: String?
			val expectsResponse: Boolean

			if (contentType.startsWith("multipart/form-data")) {
				text = context.request().getFormAttribute("text")
				attachmentPath = context.fileUploads().firstOrNull()?.let { storeUploadedFile(it) }
				expectsResponse = context.request().getFormAttribute("expectsResponse")?.toBoolean() ?: false
			} else {
				val body: JsonObject = context.bodyAsJson
				text = body.getString("text")
				attachmentPath = body.getString("attachmentPath")
				expectsResponse = body.getBoolean("expectsResponse", false)
			}

			if (text == null || text.isEmpty()) {
				context.response().apply {
					setStatusCode(400)
					putHeader("Content-Type", "application/json")
					end("""{"success": false, "message": "El campo 'text' es requerido"}""")
				}
				return@handler
			}

			log.debug("Sending notification to boss: {}", text)

			publisher.publishAction(BossMessageVerticle.Actions.SEND_MESSAGE,
				SendBossMessageRequest(text, attachmentPath, expectsResponse)) { reply ->

				if (reply.succeeded()) {
					val replyBody = reply.result().body() as JsonObject

					if (replyBody.getString("status") == Constant.REPLY_OK) {
						val id = replyBody.getString("result")

						val responseJson = JsonObject()
							.put("success", true)
							.put("id", id)
							.put("message", replyBody.getString("message"))

						val waitMinutes = replyBody.getInteger("waitMinutes")
						if (waitMinutes != null) {
							responseJson.put("waitMinutes", waitMinutes)
						}

						context.response().apply {
							setStatusCode(200)
							putHeader("Content-Type", "application/json")
							end(responseJson.encode())
						}
					} else {
						context.response().apply {
							setStatusCode(500)
							putHeader("Content-Type", "application/json")
							end(JsonObject().put("success", false).put("message", replyBody.getString("message")).encode())
						}
					}
				} else {
					log.error("Error sending notification to boss", reply.cause())
					context.response().apply {
						setStatusCode(500)
						putHeader("Content-Type", "application/json")
						end("""{"success": false, "message": "Error interno del servidor"}""")
					}
				}
			}
		} catch (e: Exception) {
			log.error("Error processing notification request", e)
			context.response().apply {
				setStatusCode(500)
				putHeader("Content-Type", "application/json")
				end("""{"success": false, "message": "Error interno del servidor"}""")
			}
		}
	}

	get("/message/:id").handler { context ->
		try {
			val id = context.pathParam("id").toLong()

			publisher.publishAction(BossMessageVerticle.Actions.GET_MESSAGE, GetBossMessageRequest(id)) { reply ->
				if (reply.succeeded()) {
					val replyBody = reply.result().body() as JsonObject

					if (replyBody.getString("status") == Constant.REPLY_OK) {
						context.response().apply {
							setStatusCode(200)
							putHeader("Content-Type", "application/json")
							end(JsonObject().put("success", true).put("data", replyBody.getJsonObject("result")).encode())
						}
					} else {
						context.response().apply {
							setStatusCode(404)
							putHeader("Content-Type", "application/json")
							end(JsonObject().put("success", false).put("message", replyBody.getString("message")).encode())
						}
					}
				} else {
					log.error("Error fetching boss message {}", id, reply.cause())
					context.response().apply {
						setStatusCode(500)
						putHeader("Content-Type", "application/json")
						end("""{"success": false, "message": "Error interno del servidor"}""")
					}
				}
			}
		} catch (e: NumberFormatException) {
			context.response().apply {
				setStatusCode(400)
				putHeader("Content-Type", "application/json")
				end("""{"success": false, "message": "El id debe ser numérico"}""")
			}
		}
	}
})
