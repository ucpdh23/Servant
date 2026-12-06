package es.xan.servantv3.webservice

import es.xan.servantv3.Constant
import es.xan.servantv3.messages.HNSummaryRequest
import es.xan.servantv3.productivity.ProductivityVerticle
import io.vertx.core.http.HttpServerResponse
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import io.vertx.ext.web.templ.thymeleaf.ThymeleafTemplateEngine
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern


/**
 * Any external sensor must use this endpoint in order to provide information about devices network status
 */
class HackerNewsController constructor(override val router: Router, var publisher : WebServerVerticle) : Controller({
	val log = LoggerFactory.getLogger(HackerNewsController::class.java.name)
	val ITEM_ID_PATTERN = Pattern.compile("id=(\\d+)")

	/**
	 * send File
	 */
	get("/hackernews").handler { context ->
		val input: File = File("hackernews.html")
		log.warn("processing input [{}]", input.absolutePath)

		val response: HttpServerResponse = context.response()
		response.sendFile(input.absolutePath)
	}

	/**
	 * GET /hackernews/summary?commentsUrl=<HN comments url>
	 *
	 * Downloads the comments of that HN discussion, summarizes them with a LLM (caching the
	 * result, see ProductivityVerticle.Actions.SUMMARIZE_HN_COMMENTS) and renders them.
	 */
	get("/hackernews/summary").handler { context ->
		val commentsUrl = context.request().getParam("commentsUrl")
		val matcher = if (commentsUrl != null) ITEM_ID_PATTERN.matcher(commentsUrl) else null

		if (matcher == null || !matcher.find()) {
			context.response().apply {
				statusCode = 400
				end("Falta o es inválido el parámetro 'commentsUrl'")
			}
			return@handler
		}

		val itemId = matcher.group(1)
		val engine = ThymeleafTemplateEngine.create(context.vertx())

		// Un hilo grande puede necesitar varias llamadas sucesivas al LLM; el timeout por defecto
		// del event bus (30s) no basta, así que se usa uno más generoso solo para esta acción.
		publisher.publishAction(ProductivityVerticle.Actions.SUMMARIZE_HN_COMMENTS, HNSummaryRequest(itemId), TimeUnit.MINUTES.toMillis(10)) { reply ->
			val payload = java.util.HashMap<String, Any>()
			payload["itemId"] = itemId
			payload["commentsUrl"] = commentsUrl

			if (reply.succeeded()) {
				val replyBody = reply.result().body() as JsonObject
				if (Constant.REPLY_OK == replyBody.getString("status")) {
					payload["summary"] = replyBody.getString("message")
				} else {
					payload["error"] = replyBody.getString("message")
				}
			} else {
				log.error("Error summarizing HN comments for item [{}]", itemId, reply.cause())
				payload["error"] = "Error interno del servidor"
			}

			engine.render(payload, "templates/hackernews-summary.html") { res ->
				if (res.succeeded()) {
					context.response().putHeader("Content-Type", "text/html; charset=utf-8").end(res.result())
				} else {
					log.error("cannot render hackernews-summary", res.cause())
					context.response().apply {
						statusCode = 500
						end("Error generando la página de resumen")
					}
				}
			}
		}
	}

})