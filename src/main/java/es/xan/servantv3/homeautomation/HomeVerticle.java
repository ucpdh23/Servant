package es.xan.servantv3.homeautomation;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import es.xan.servantv3.*;
import es.xan.servantv3.MessageBuilder.ReplyBuilder;
import es.xan.servantv3.lamp.LampVerticle;
import es.xan.servantv3.messages.Event;
import es.xan.servantv3.messages.*;
import es.xan.servantv3.network.NetworkVerticle;
import es.xan.servantv3.parrot.ParrotVerticle;
import es.xan.servantv3.productivity.ProductivityVerticle;
import es.xan.servantv3.sensors.SensorVerticle;
import es.xan.servantv3.temperature.TemperatureUtils;
import es.xan.servantv3.temperature.TemperatureVerticle;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.templ.thymeleaf.ThymeleafTemplateEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.thymeleaf.extras.java8time.dialect.Java8TimeDialect;
import software.amazon.awssdk.services.internetmonitor.model.Network;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static es.xan.servantv3.Scheduler.at;
import static es.xan.servantv3.Scheduler.in;

/**
 * Home automation verticle.
 * 
 * @author alopez
 *
 */
public class HomeVerticle extends AbstractServantVerticle {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(HomeVerticle.class);

	private Map<String, Person> mPopulation = new HashMap<>();
	private List<String> mMasters;
	private String mBoss;
	private Scheduler mScheduler;
	private UUID mScheduledTask;
	private UUID mScheduledTaskHN;

	private ThymeleafTemplateEngine engine;

	private static final boolean OUTSIDE_HOME = false;
	private static final boolean INSIDE_HOME = true;

	public HomeVerticle() {
		super(Constant.HOME_VERTICLE);
		
		supportedActions(
			Actions.values());
		
		supportedEvents(
			Events.PARRONT_AVAILABLE,
			Events.NO_TEMPERATURE_INFO,  
			Events.NETWORK_DEVICES_STATUS_UPDATED,
			Events.LAUNDRY_OFF,
			Events.WATER_LEAK_STATUS_CHANGED,
			Events.HN_SUMMARY_READY);
	}

	@SuppressWarnings("unchecked")
	public void start() {
		super.start();

		this.engine = ThymeleafTemplateEngine.create(this.vertx);
		this.engine.getThymeleafTemplateEngine().addDialect(new Java8TimeDialect());

		final JsonArray homeConfig = vertx.getOrCreateContext().config().getJsonArray("HomeVerticle");
		this.mPopulation = loadPopulation(homeConfig.getList());

		JsonArray masters = vertx.getOrCreateContext().config().getJsonArray("masters");
		this.mMasters = loadMasters(masters.getList());
		this.mBoss = this.mMasters.get(0);

		this.mScheduler = new Scheduler(getVertx());

		this.mScheduledTask = mScheduler.scheduleTask(at(LocalTime.of(8,0)), (UUID id) -> { publishAction(Actions.REPORT_TEMPERATURE);  return true; });
		this.mScheduledTaskHN = mScheduler.scheduleTask(at(LocalTime.of(6,30)), (UUID id) -> { publishAction(Actions.REPORT_HN);  return true; });


		LOGGER.info("Started HomeVerticle");
	}


	public enum Actions implements Action {
		DOOR_OPEN(null),
		GET_HOME_STATUS(null),
		NOTIFY_BOSS(TextMessageToTheBoss.class),
		NOTIFY_ALL_BOSS(TextMessageToTheBoss.class),
		REPORT_TEMPERATURE(null),
		REPORT_HN(null),
		MANAGE_VIDEO(Recorded.class),
		SHUTDOWN_SECURITY(null),
		PROCESS_DEVICE_SECURITY(TextMessage.class),
		PHONE_CALL(PhoneCallRequest.class)
		;
		
		Class<?> beanClass;
		
		private Actions(Class<?> beanClass) {
			this.beanClass = beanClass;
		}
		
		@Override
		public Class<?> getPayloadClass() {
			return beanClass;
		}
	}

	public void door_open() {
		publishEvent(Events.DOOR_STATUS_CHANGED, new NewStatus("on"));
	}

	/**
	 * Lightweight config, as an alternative to app.json's JSON nesting for a handful of simple
	 * values - loaded fresh on every call (no restart needed to pick up an edit), relative to
	 * the process' working directory, same place app.json lives (see src/main/sh/vertxd).
	 * Missing file/key degrades to "", not a hard failure.
	 */
	private String loadAppProperty(String key) {
		Properties properties = new Properties();
		try (FileInputStream in = new FileInputStream("app.properties")) {
			properties.load(in);
		} catch (IOException e) {
			LOGGER.warn("cannot read app.properties, [{}] will be empty", key, e);
		}
		return properties.getProperty(key, "");
	}

	public void phone_call(final PhoneCallRequest request) {
		try {
			// Digits only: this ends up unsanitized in the file path below, and
			// SSHUtils.runLocalCommand splits its command string on whitespace (no real shell),
			// so anything else in app.properties' phoneNumber (spaces, "+", ...) would corrupt it.
			String phoneNumber = loadAppProperty("phoneNumber").replaceAll("[^0-9]", "");

			String command = "bash /opt/servant/make_call.sh";

			String text = request == null ? null : request.getText();
			if (text != null && !text.isBlank()) {
				File textFile = new File(System.getProperty("java.io.tmpdir"),
						"call_" + System.currentTimeMillis() + "_" + phoneNumber + ".txt");
				try (BufferedWriter writer = new BufferedWriter(new FileWriter(textFile))) {
					writer.write(text);
				}
				command += " " + textFile.getAbsolutePath();
			}

			SSHUtils.runLocalCommand(command);
		} catch (Exception e) {
			LOGGER.error("Error", e);
		}
	}

	public void report_hn(final Message<JsonObject> msg) {
		publishAction(ProductivityVerticle.Actions.RESOLVE_YESTERDAY_ITEMS, response -> {
		  	LOGGER.info("report_hn [{}]", response.result());

			Object result = response.result().body();
			LOGGER.info("result [{}]", result);

			JsonObject object = (JsonObject)  result;
			JsonArray array = object.getJsonArray("result");

			final File output = new File("hackernews.html");
			_create_image(array.getList(), output);
		});
	}

	protected void _create_image(List<JsonObject> list, File output) {
		LOGGER.info("_create_image", list);

		Map<String, Object> payload = new HashMap<>();
		payload.put("items", list);

		engine.render(payload, "templates/hackernews.html", res -> {
			if (res.succeeded()) {
				Buffer buffer = res.result();

				LOGGER.info("creating file [{}-{}]", output.getAbsolutePath(), output.toURI());
				try (BufferedWriter writer = new BufferedWriter(new FileWriter(output))) {
					writer.write(buffer.toString());
				} catch (IOException e) {
					LOGGER.error("cannot create hackernews", e);
					throw new RuntimeException(e);
				}
			} else {
				LOGGER.error("cannot create hackernews", res.cause());
				throw new RuntimeException(res.cause());
			}
		});


	}


	public void water_leak_status_changed(final NewStatus status) {
		LOGGER.info("water_leak_status_changed: [{}]", status.getStatus());
		if ("true".equals(status.getStatus())) {
			publishAction(Actions.NOTIFY_ALL_BOSS, new TextMessageToTheBoss("detectada fuga de agua"));
		} else {
//			publishAction(Actions.NOTIFY_ALL_BOSS, new TextMessageToTheBoss("detectado algo de agua" + status.getStatus()));
			LOGGER.info("detectado algo de agua [{}]", status.getStatus());
		}
	}

	public void hn_summary_ready(final HNSummaryReady payload) {
		publishAction(Actions.NOTIFY_ALL_BOSS,
				new TextMessageToTheBoss("📰 " + payload.getTitle() + "\n\n" + payload.getSummary()));
	}

	public void shutdown_security(final Message<Object> msg) {
		this.publishRawAction("SHUTDOWN_SECURITY");
	}

	public void process_device_security(final TextMessage msg) {
		String content = msg.getMessage();
		String query = content.split("\t")[0];
		String answer = content.split("\t")[1];

		String mac = query.split("mac:")[1].split(" ")[0];
		Device device = this.notified.get(mac);
		if (device == null) return;

		if (answer.toLowerCase().contains("si") || answer.toLowerCase().contains("sí") || answer.toLowerCase().contains("yes")) {
			device.setSecurity(DeviceSecurity.INSECURE);
		} else {
			device.setSecurity(DeviceSecurity.SECURE);
		}

		publishAction(NetworkVerticle.Actions.UPDATE_DEVICE_SECURITY, device);

	}

	public void manage_video(Recorded recorded) {
		LOGGER.debug("recorded [{}-{}-{}]", recorded.getFilepath(), new File(recorded.getFilepath()).exists(), recorded.getCode());

		this.mMasters.forEach( master -> {
			VideoMessage message = new VideoMessage(master, "", recorded.getFilepath());
			publishAction(ParrotVerticle.Actions.SEND_VIDEO, message);
			publishEvent(Events.VIDEO_RECORDED);
		});
	}

	UUID mLampOffScheduledTask = null;

	public void get_home_status(Message<Object> message) {
		ReplyBuilder builder = MessageBuilder.createReply();
		
		List<JsonObject> persons = this.mPopulation.values().stream().map(person -> { return JsonUtils.toJson(person);}).collect(Collectors.toList());
		builder.setResult(persons);
		
		message.reply(builder.build());
	}
	
	public void report_temperature(Message<Object> message) {
		publishAction(TemperatureVerticle.Actions.QUERY, TemperatureUtils.buildMinTempQuery("bedRoom", 10 * 3600 * 1000), response -> {
			for (String master : this.mMasters) {
				publishAction(ParrotVerticle.Actions.SEND, new TextMessage(master, TemperatureUtils.toString(response.result())));
			}
		});
	}
	

	public void no_temperature_info(Room room) {
		notify_boss(new TextMessageToTheBoss("no temperature info since 1 hour for room " + room.getName()));
	}
	
	
	public void notify_boss(TextMessageToTheBoss content) {
		TextMessage message = new TextMessage(this.mBoss, content.getMessage());
		publishAction(ParrotVerticle.Actions.SEND, message);
	}
	
	public void notify_all_boss(TextMessageToTheBoss content, Message<Object> _message) {
		this.mMasters.forEach( master -> {
			TextMessage message = new TextMessage(master, content.getMessage());
			publishAction(ParrotVerticle.Actions.SEND, message);
		});
		
		MessageBuilder.ReplyBuilder builder = new MessageBuilder.ReplyBuilder();
		builder.setOk();
    	builder.setMessage("Done");
    
    	_message.reply(builder.build());
	}

	Map<String, Device> notified = new HashMap<>();

	public void network_devices_status_updated(Device device) {
		Person person = mPopulation.get(device.getMac());
		if (person != null) {
			if (!person.getInHome() && DeviceStatus.UP.equals(device.getStatus())) {
				updatePerson(person, INSIDE_HOME);
			} else if (person.getInHome() && DeviceStatus.DOWN.equals(device.getStatus())) {
				updatePerson(person, OUTSIDE_HOME);
			}
		}

		if (DeviceSecurity.UNKNOWN.equals(device.getSecurity())) {
			if (!notified.containsKey(device.getMac())) {
				notified.put(device.getMac(), device);
				this.mMasters.forEach( master -> {
					TextMessage message = new TextMessage(master, "Is device ip:" + device.getUser() + " mac:" + device.getMac() + " dangerous?");
					publishAction(ParrotVerticle.Actions.SEND, message);
				});
			}
		}
		
	}


	public void laundry_off(Power power) {
		this.mMasters.forEach( master -> publishAction(ParrotVerticle.Actions.SEND, new TextMessage(master, "My laundry just finished: " + power)));
	}
	
	/**
	 * Activates the chat channels with the established users.
	 */
	public void parront_available() {
		for (String user : mMasters) {
			LOGGER.debug("creating chat for user [{}]", user);
			publishAction(es.xan.servantv3.parrot.ParrotVerticle.Actions.CREATE_CHAT, new OpenChat(user));;
		}
	}
		
	private void updatePerson(Person person, boolean atHome) {
		person.setInHome(atHome);
		
		if (atHome) {
			publishEvent(Events.PERSON_AT_HOME, person);
		} else {
			publishEvent(Events.PERSON_LEAVE_HOME, person);
		}
	}


	private List<String> loadMasters(List<JsonObject> list) {
		final List<String> result = new ArrayList<>();
		for (JsonObject item : list) {
			result.add(item.getString("email"));
		}
		
		return result;
	}


	private Map<String, Person> loadPopulation(List<JsonObject> l_devices) {
		final Map<String,Person> result = new HashMap<>();
		l_devices.stream().forEach(it -> {
			result.put(
					it.getString("mac"),
					new Person(
						it.getString("name"),
						false));
		});
		
		return result;
	}


}

