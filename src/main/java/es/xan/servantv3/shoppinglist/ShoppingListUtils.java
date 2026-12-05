package es.xan.servantv3.shoppinglist;

import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import org.apache.commons.io.FileUtils;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;

public class ShoppingListUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(ShoppingListUtils.class);

    private static final File container = new File("/opt/documents/shoppingList");

    private static File currentFile;

    static {
        List<String> l_files = new ArrayList<>();

        String[] list = container.list();
        Arrays.sort(list, String::compareTo);

        String last = list[list.length-1];
        currentFile = new File(container, last);
    }


    public static String listToString(boolean withIndex) throws IOException {
        return format(FileUtils.readLines(currentFile, "utf-8"), withIndex);
    }

    /**
     * Lists the dates (yyyyMMddHHmmss) of every shopping list saved so far, oldest first.
     */
    public static List<String> listDates() {
        String[] list = container.list();
        if (list == null) return new ArrayList<>();

        List<String> dates = new ArrayList<>();
        for (String fileName : list) {
            if (fileName.endsWith(".txt")) {
                dates.add(fileName.substring(0, fileName.length() - ".txt".length()));
            }
        }

        Collections.sort(dates);
        return dates;
    }

    /**
     * Reads a past shopping list, identified by the date returned by {@link #listDates()}.
     */
    public static String listToString(String date, boolean withIndex) throws IOException {
        File file = resolveFile(date);
        return format(FileUtils.readLines(file, "utf-8"), withIndex);
    }

    private static File resolveFile(String date) throws IOException {
        if (date == null || !date.matches("\\d{14}")) {
            throw new IOException("Fecha inválida, se espera el formato yyyyMMddHHmmss");
        }

        File file = new File(container, date + ".txt");
        if (!file.exists()) {
            throw new IOException("No existe ninguna lista de la compra para la fecha " + date);
        }

        return file;
    }

    private static String format(List<String> strings, boolean withIndex) {
        String output = "";

        for (int i = 0; i < strings.size(); i++) {
            output +=   ((withIndex)? Integer.toString(i + 1) + ". " : "")
                        + strings.get(i)
                        + ((i < strings.size() - 1)? "\n" : "");
        }

        return output;
    }

    public static boolean deleteItem(int item) throws IOException {
        int index = item - 1;

        final List<String> strings = FileUtils.readLines(currentFile, "utf-8");

        if (index < 0 || index >= strings.size()) return false;

        strings.remove(index);

        FileUtils.writeLines(currentFile, strings, false);

        return true;
    }

    public static void clearList() throws IOException {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMddHHmmss");
        Date now = new Date();
        String strDate = sdf.format(now);

        currentFile = new File(container, strDate + ".txt");
        FileUtils.writeLines(currentFile, new ArrayList<>(), false);
    }

    public static void addToList(String message) throws IOException {
        final List<String> strings = FileUtils.readLines(currentFile, "utf-8");

        strings.add(message);

        FileUtils.writeLines(currentFile, strings, false);
    }

    public static List<String> list() throws IOException {
        return FileUtils.readLines(currentFile, "utf-8");
    }
}
