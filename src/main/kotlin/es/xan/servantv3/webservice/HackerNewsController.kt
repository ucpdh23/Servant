package es.xan.servantv3.webservice

import es.xan.servantv3.Constant
import es.xan.servantv3.messages.HNImportanceRequest
import es.xan.servantv3.messages.HNSearchRequest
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
	 * GET /hackernews/browse
	 *
	 * Página interactiva (filtros, orden, paginación, marcar interesante, pedir resumen) sobre
	 * GET /hackernews/items. No sustituye a /hackernews, que sigue igual.
	 */
	get("/hackernews/browse").handler { context ->
		val engine = ThymeleafTemplateEngine.create(context.vertx())
		engine.render(java.util.HashMap<String, Any>(), "templates/hackernews-browse.html") { res ->
			if (res.succeeded()) {
				context.response().putHeader("Content-Type", "text/html; charset=utf-8").end(res.result())
			} else {
				log.error("cannot render hackernews-browse", res.cause())
				context.response().apply {
					statusCode = 500
					end("Error generando la página de búsqueda")
				}
			}
		}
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

	/**
	 * GET /hackernews/items?dateFrom=&dateTo=&tag=&sortBy=date|comments&sortDir=asc|desc&page=&pageSize=
	 *
	 * Listado dinámico (filtros + orden + paginación) sobre productivity_hn, con itemId,
	 * hasSummary e interesting añadidos por cada noticia. No afecta a /hackernews.
	 */
	get("/hackernews/items").handler { context ->
		val request = context.request()
		val searchRequest = HNSearchRequest(
			dateFrom = request.getParam("dateFrom"),
			dateTo = request.getParam("dateTo"),
			tag = request.getParam("tag"),
			sortBy = request.getParam("sortBy") ?: "date",
			sortDir = request.getParam("sortDir") ?: "desc",
			page = request.getParam("page")?.toIntOrNull() ?: 1,
			pageSize = request.getParam("pageSize")?.toIntOrNull() ?: 20
		)

		publisher.publishAction(ProductivityVerticle.Actions.SEARCH_ITEMS, searchRequest) { reply ->
			if (reply.succeeded()) {
				val replyBody = reply.result().body() as JsonObject
				context.response().putHeader("Content-Type", "application/json")
					.end(replyBody.getJsonObject("result").encode())
			} else {
				log.error("Error buscando noticias HN", reply.cause())
				context.response().apply {
					statusCode = 500
					putHeader("Content-Type", "application/json")
					end("""{"error": "Error interno del servidor"}""")
				}
			}
		}
	}

	/**
	 * POST /hackernews/items/:itemId/summary
	 *
	 * Encola la generación (o recuperación de caché) del resumen de forma asíncrona: responde al
	 * momento con un ack, y el resumen de verdad llega luego por Telegram (vía Events.HN_SUMMARY_READY,
	 * ver HomeVerticle.hn_summary_ready).
	 */
	post("/hackernews/items/:itemId/summary").handler { context ->
		val itemId = context.pathParam("itemId")

		publisher.publishAction(ProductivityVerticle.Actions.REQUEST_SUMMARY_ASYNC, HNSummaryRequest(itemId)) { reply ->
			if (reply.succeeded()) {
				val replyBody = reply.result().body() as JsonObject
				if (Constant.REPLY_OK == replyBody.getString("status")) {
					context.response().apply {
						statusCode = 202
						putHeader("Content-Type", "application/json")
						end(JsonObject().put("message", replyBody.getString("message")).encode())
					}
				} else {
					context.response().apply {
						statusCode = 500
						putHeader("Content-Type", "application/json")
						end(JsonObject().put("error", replyBody.getString("message")).encode())
					}
				}
			} else {
				log.error("Error encolando resumen para item [{}]", itemId, reply.cause())
				context.response().apply {
					statusCode = 500
					putHeader("Content-Type", "application/json")
					end("""{"error": "Error interno del servidor"}""")
				}
			}
		}
	}

	/**
	 * PUT /hackernews/items/:itemId/importance
	 *
	 * Body (JSON): {"interesting": 0..10}
	 */
	put("/hackernews/items/:itemId/importance").handler { context ->
		val itemId = context.pathParam("itemId")
		val body = context.bodyAsJson
		val interesting = body?.getInteger("interesting")

		if (interesting == null || interesting < 0 || interesting > 10) {
			context.response().apply {
				statusCode = 400
				putHeader("Content-Type", "application/json")
				end("""{"error": "El campo 'interesting' es requerido y debe estar entre 0 y 10"}""")
			}
			return@handler
		}

		publisher.publishAction(ProductivityVerticle.Actions.SET_IMPORTANCE, HNImportanceRequest(itemId, interesting)) { reply ->
			if (reply.succeeded()) {
				context.response().putHeader("Content-Type", "application/json").end("""{"success": true}""")
			} else {
				log.error("Error marcando importancia para item [{}]", itemId, reply.cause())
				context.response().apply {
					statusCode = 500
					putHeader("Content-Type", "application/json")
					end("""{"error": "Error interno del servidor"}""")
				}
			}
		}
	}

})