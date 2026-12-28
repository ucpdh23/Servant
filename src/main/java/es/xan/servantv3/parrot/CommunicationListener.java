package es.xan.servantv3.parrot;

public interface CommunicationListener {
	void onMessage(String sender, String message);

	void onFile(String sender, String filepath);

	void onLocation(String sender, double lat, double lon);
}
