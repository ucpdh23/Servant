package es.xan.servantv3.webservice

import es.xan.servantv3.Constant
import es.xan.servantv3.document.DocumentVerticle
import es.xan.servantv3.messages.GenerateDocumentRequest
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import org.slf4j.LoggerFactory

/**
 * POST /documents/:project/:document
 *
 * Body: the markdown source of the document (optionally containing ```mermaid fenced blocks).
 * Renders it to PDF and stores it in Dropbox as <project>/<document>.pdf (see DocumentVerticle).
 */
class DocumentController constructor(override val router: Router, var publisher: WebServerVerticle) : Controller({

	val log = LoggerFactory.getLogger(DocumentController::class.java.name)

	post("/documents/:project/:document").handler { context ->
		val project = context.pathParam("project")
		val document = context.pathParam("document")
		val markdown = context.body().asString()

		if (markdown.isNullOrBlank()) {
			context.response().apply {
				setStatusCode(400)
				putHeader("Content-Type", "application/json")
				end(JsonObject().put("success", false)
					.put("message", "El body debe contener el markdown del documento").encode())
			}
			return@handler
		}

		log.debug("generating document {}/{}", project, document)

		publisher.publishAction(DocumentVerticle.Actions.GENERATE_DOCUMENT,
			GenerateDocumentRequest(project, document, markdown)) { reply ->

			if (reply.succeeded()) {
				val body = reply.result().body() as JsonObject

				if (body.getString("status") == Constant.REPLY_OK) {
					context.response().apply {
						setStatusCode(200)
						putHeader("Content-Type", "application/json")
						end(JsonObject().put("success", true).put("path", body.getString("result")).encode())
					}
				} else {
					context.response().apply {
						setStatusCode(500)
						putHeader("Content-Type", "application/json")
						end(JsonObject().put("success", false).put("message", body.getString("message")).encode())
					}
				}
			} else {
				log.error("error generating document {}/{}", project, document, reply.cause())
				context.response().apply {
					setStatusCode(500)
					putHeader("Content-Type", "application/json")
					end(JsonObject().put("success", false).put("message", "Error interno del servidor").encode())
				}
			}
		}
	}
})
