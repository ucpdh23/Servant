package es.xan.servantv3.dropbox;

import es.xan.servantv3.AbstractServantVerticle;
import es.xan.servantv3.Action;
import es.xan.servantv3.Constant;
import es.xan.servantv3.MessageBuilder;
import es.xan.servantv3.messages.UploadFileRequest;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;

/**
 * Talks to the Dropbox HTTP API (https://www.dropbox.com/developers/documentation/http/documentation).
 *
 * Expects a Dropbox app with "App folder" access and a long-lived OAuth2 refresh token
 * (short-lived access tokens are minted on demand from it, see {@link #refreshAccessToken()}).
 *
 * Configuration (DropboxVerticle section):
 * <pre>
 * {
 *   "appKey": "...",
 *   "appSecret": "...",
 *   "refreshToken": "...",
 *   "rootFolder": "/documents"
 * }
 * </pre>
 */
public class DropboxVerticle extends AbstractServantVerticle {

	private static final Logger LOGGER = LoggerFactory.getLogger(DropboxVerticle.class);

	private static final String TOKEN_HOST = "api.dropboxapi.com";
	private static final String CONTENT_HOST = "content.dropboxapi.com";

	// refresh a bit before the real expiry to avoid races with in-flight uploads
	private static final long EXPIRY_SAFETY_MARGIN_MS = 60_000;

	private WebClient mClient;
	private JsonObject mConfiguration;
	private String mRootFolder;

	private volatile String mAccessToken;
	private volatile long mAccessTokenExpiryEpochMs;

	public DropboxVerticle() {
		super(Constant.DROPBOX_VERTICLE);

		supportedActions(Actions.values());
	}

	@Override
	public void start() {
		super.start();

		this.mConfiguration = Vertx.currentContext().config().getJsonObject("DropboxVerticle");
		this.mRootFolder = normalizeFolder(this.mConfiguration.getString("rootFolder", "/documents"));

		this.mClient = WebClient.create(getVertx(), new WebClientOptions().setSsl(true));

		LOGGER.info("started DropboxVerticle, rootFolder=[{}]", this.mRootFolder);
	}

	public enum Actions implements Action {
		UPLOAD_FILE(UploadFileRequest.class)
		;

		private final Class<?> mMessageClass;

		Actions(Class<?> messageClass) {
			this.mMessageClass = messageClass;
		}

		@Override
		public Class<?> getPayloadClass() {
			return mMessageClass;
		}
	}

	public void upload_file(UploadFileRequest request, Message<Object> msg) {
		LOGGER.debug("uploading file [{}] to dropbox", request.getPath());

		final byte[] content = Base64.getDecoder().decode(request.getContentBase64());
		final String dropboxPath = this.mRootFolder + "/" + stripLeadingSlash(request.getPath());

		refreshAccessToken()
			.compose(accessToken -> uploadFile(accessToken, dropboxPath, content))
			.onSuccess(result -> {
				MessageBuilder.ReplyBuilder reply = MessageBuilder.createReply();
				reply.setOk();
				reply.setMessage(dropboxPath);
				msg.reply(reply.build());
			})
			.onFailure(error -> {
				LOGGER.error("failed to upload file [{}] to dropbox", dropboxPath, error);

				MessageBuilder.ReplyBuilder reply = MessageBuilder.createReply();
				reply.setError();
				reply.setMessage(error.getMessage());
				msg.reply(reply.build());
			});
	}

	private io.vertx.core.Future<String> refreshAccessToken() {
		if (this.mAccessToken != null && System.currentTimeMillis() < this.mAccessTokenExpiryEpochMs) {
			return io.vertx.core.Future.succeededFuture(this.mAccessToken);
		}

		final String appKey = this.mConfiguration.getString("appKey");
		final String appSecret = this.mConfiguration.getString("appSecret");
		final String refreshToken = this.mConfiguration.getString("refreshToken");

		return this.mClient.post(443, TOKEN_HOST, "/oauth2/token")
			.putHeader("Content-Type", "application/x-www-form-urlencoded")
			.sendBuffer(Buffer.buffer(
				"grant_type=refresh_token"
					+ "&refresh_token=" + urlEncode(refreshToken)
					+ "&client_id=" + urlEncode(appKey)
					+ "&client_secret=" + urlEncode(appSecret)))
			.compose(response -> {
				if (response.statusCode() != 200) {
					return io.vertx.core.Future.failedFuture(
						"dropbox token refresh failed with status " + response.statusCode() + ": " + response.bodyAsString());
				}

				final JsonObject body = response.bodyAsJsonObject();
				final String accessToken = body.getString("access_token");
				final int expiresInSeconds = body.getInteger("expires_in", 14400);

				this.mAccessToken = accessToken;
				this.mAccessTokenExpiryEpochMs = System.currentTimeMillis()
					+ (expiresInSeconds * 1000L) - EXPIRY_SAFETY_MARGIN_MS;

				return io.vertx.core.Future.succeededFuture(accessToken);
			});
	}

	private io.vertx.core.Future<Void> uploadFile(String accessToken, String dropboxPath, byte[] content) {
		final JsonObject apiArg = new JsonObject()
			.put("path", dropboxPath)
			.put("mode", "overwrite")
			.put("autorename", false)
			.put("mute", false);

		return this.mClient.post(443, CONTENT_HOST, "/2/files/upload")
			.putHeader("Authorization", "Bearer " + accessToken)
			.putHeader("Content-Type", "application/octet-stream")
			.putHeader("Dropbox-API-Arg", apiArg.encode())
			.sendBuffer(Buffer.buffer(content))
			.compose(response -> {
				if (response.statusCode() != 200) {
					return io.vertx.core.Future.<Void>failedFuture(
						"dropbox upload failed with status " + response.statusCode() + ": " + response.bodyAsString());
				}

				return io.vertx.core.Future.succeededFuture();
			});
	}

	private static String normalizeFolder(String folder) {
		if (folder == null || folder.isBlank() || "/".equals(folder)) {
			return "";
		}

		String normalized = folder.startsWith("/") ? folder : "/" + folder;
		return normalized.endsWith("/") ? normalized.substring(0, normalized.length() - 1) : normalized;
	}

	private static String stripLeadingSlash(String path) {
		return path.startsWith("/") ? path.substring(1) : path;
	}

	private static String urlEncode(String value) {
		return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
	}
}
