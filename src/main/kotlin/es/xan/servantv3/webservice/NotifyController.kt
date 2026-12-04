package es.xan.servantv3.webservice

import es.xan.servantv3.Constant
import es.xan.servantv3.boss.BossMessageVerticle
import es.xan.servantv3.messages.GetBossMessageRequest
import es.xan.servantv3.messages.SendBossMessageRequest
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import org.slf4j.LoggerFactory

/**
 * POST /notify/boss
 *
 * Body (JSON): {"text": "...", "attachmentPath": "..."}  -- attachmentPath is optional, and must be
 * a file already reachable by the Servant process (e.g. written there by the calling skill/agent).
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

		Body (JSON):
		  text           (string, required)  message to send to the boss.
		  attachmentPath (string, optional)  absolute path of a file already reachable by the Servant
		                                     process (same machine/container, or a shared volume). If
		                                     present, it is attached to the Telegram message. Any file
		                                     type is supported (PDF, image, etc.), not just video.

		Response (200): {"success": true, "id": "42", "message": "Consulta GET /message/42..."}
		Keep 'id' to poll for the answer. Errors look like {"success": false, "message": "..."}.

		## GET /message/:id

		Response (200):
		{
		  "success": true,
		  "data": {
		    "id": 42,
		    "text": "...",
		    "attachmentPath": "...",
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

	get("/notify/boss/help").handler { context ->
		context.response().apply {
			setStatusCode(200)
			putHeader("Content-Type", "text/plain; charset=utf-8")
			end(help)
		}
	}

	post("/notify/boss").handler { context ->
		try {
			val body: JsonObject = context.bodyAsJson
			val text = body.getString("text")
			val attachmentPath = body.getString("attachmentPath")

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
				SendBossMessageRequest(text, attachmentPath)) { reply ->

				if (reply.succeeded()) {
					val replyBody = reply.result().body() as JsonObject

					if (replyBody.getString("status") == Constant.REPLY_OK) {
						val id = replyBody.getString("result")

						context.response().apply {
							setStatusCode(200)
							putHeader("Content-Type", "application/json")
							end(JsonObject()
								.put("success", true)
								.put("id", id)
								.put("message", replyBody.getString("message")).encode())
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
