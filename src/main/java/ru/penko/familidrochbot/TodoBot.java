package ru.penko.familidrochbot;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.GetFile;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.File;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.Voice;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboard;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.KeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.KeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;
import org.vosk.Model;
import org.vosk.Recognizer;

public class TodoBot implements LongPollingSingleThreadUpdateConsumer {
    private static final String ADD_BUTTON = "Добавить дело";
    private static final String LIST_BUTTON = "Список дел";
    private static final String REGULAR_BUTTON = "Регулярные дела";
    private static final String BROADCAST_BUTTON = "Рассылка";
    private static final String HOME_BUTTON = "Вернуться на главный экран";
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");
    private static final Path TEMP_DIR = Path.of("target", "voice");
    private static final Path DEFAULT_VOSK_MODEL_PATH = Path.of("target", "vosk-model-small-ru-0.22");
    private static final String DEFAULT_VOSK_MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip";
    private static final long GLOBAL_BROADCAST_CHAT_ID = 0L;
    private static final ZoneId USER_ZONE = ZoneId.of(System.getenv().getOrDefault("BOT_USER_TIME_ZONE", "Asia/Yekaterinburg"));
    private static final ZoneId SERVER_ZONE = ZoneId.of(System.getenv().getOrDefault("BOT_SERVER_TIME_ZONE", "UTC"));

    private final TelegramClient telegramClient;
    private final String botToken;
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final Model voskModel;
    private final List<String> todos = Collections.synchronizedList(new ArrayList<>());
    private final List<String> regulars = Collections.synchronizedList(new ArrayList<>());
    private final Map<Long, Mode> chatModes = new ConcurrentHashMap<>();
    private final Map<Long, BroadcastConfig> broadcasts = new ConcurrentHashMap<>();
    private final Map<String, Long> usersByUsername = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "todo-bot-scheduler");
        thread.setDaemon(true);
        return thread;
    });
    private final RegularsConfig regularsConfig = new RegularsConfig();
    private ScheduledFuture<?> regularsRollupScheduled;

    public TodoBot(TelegramClient telegramClient, String botToken) {
        this.telegramClient = telegramClient;
        this.botToken = botToken;
        this.voskModel = loadVoskModel();
        ensureDatabaseSchema();
        migrateLegacyTimeSettingsIfNeeded();
        loadTodos();
        loadRegulars();
        loadRegularsSchedule();
        loadUsers();
        loadBroadcasts();
        rescheduleAllBroadcasts();
        scheduleNextRegularsRollup();
    }

    @Override
    public void consume(Update update) {
        if (update.hasCallbackQuery()) {
            handleCallback(update.getCallbackQuery());
            return;
        }

        if (!update.hasMessage()) {
            return;
        }

        Message message = update.getMessage();
        long chatId = message.getChatId();
        Mode mode = chatModes.getOrDefault(chatId, Mode.IDLE);

        if (message.hasVoice()) {
            handleVoiceMessage(message, mode);
            return;
        }

        if (!message.hasText()) {
            return;
        }

        String text = message.getText().trim();

        if (chatId > 0 && message.getFrom() != null && message.getFrom().getUserName() != null && !message.getFrom().getUserName().isBlank()) {
            registerPrivateUser(message.getFrom().getUserName(), chatId);
        }

        if ("/start".equals(text)) {
            chatModes.put(chatId, Mode.IDLE);
            send(chatId, "Привет. Это общий список дел.", mainMenuKeyboard());
            return;
        }

        if (HOME_BUTTON.equals(text)) {
            chatModes.put(chatId, Mode.IDLE);
            send(chatId, "Главное меню.", mainMenuKeyboard());
            return;
        }

        if (mode == Mode.ADDING_TODO) {
            addTodo(text);
            chatModes.put(chatId, Mode.IDLE);
            send(chatId, "Добавил и сохранил: " + text, mainMenuKeyboard());
            return;
        }

        if (mode == Mode.ADDING_REGULAR) {
            addRegular(text);
            chatModes.put(chatId, Mode.IDLE);
            send(chatId, "Добавил регулярное дело: " + text, regularMenuKeyboard());
            return;
        }

        if (mode == Mode.SETTING_REGULAR_DAY) {
            handleRegularDayInput(chatId, text);
            return;
        }

        if (mode == Mode.SETTING_REGULAR_TIME) {
            handleRegularTimeInput(chatId, text);
            return;
        }

        if (mode == Mode.SETTING_BROADCAST_TIME) {
            handleBroadcastTimeInput(chatId, text);
            return;
        }

        if (mode == Mode.ADDING_BROADCAST_USER) {
            handleBroadcastUserInput(chatId, text);
            return;
        }

        if (LIST_BUTTON.equals(text)) {
            send(chatId, buildTodoList(), todoListKeyboard());
            return;
        }

        if (REGULAR_BUTTON.equals(text)) {
            send(chatId, regularSectionText(), regularMenuKeyboard());
            return;
        }

        if ("Добавить регулярное дело".equals(text)) {
            chatModes.put(chatId, Mode.ADDING_REGULAR);
            send(chatId, "Напиши регулярное дело одним сообщением.", regularMenuKeyboard());
            return;
        }

        if ("Список регулярных дел".equals(text)) {
            send(chatId, buildRegularsText(), regularTasksKeyboard());
            return;
        }

        if ("Настройки регулярных дел".equals(text)) {
            send(chatId, buildRegularSettingsText(), regularSettingsKeyboard());
            return;
        }

        if (ADD_BUTTON.equals(text)) {
            chatModes.put(chatId, Mode.ADDING_TODO);
            send(chatId, "Напиши дело одним сообщением.", mainMenuKeyboard());
            return;
        }

        if (BROADCAST_BUTTON.equals(text)) {
            send(chatId, broadcastStatusText(chatId), broadcastMenuKeyboard(chatId));
            return;
        }

        send(chatId, "Нажми кнопку в меню.", mainMenuKeyboard());
    }

    private void registerPrivateUser(String username, long chatId) {
        usersByUsername.put(normalizeUsername(username), chatId);
        saveUsers();
    }

    private void addTodo(String todo) {
        synchronized (todos) {
            todos.add(todo);
            saveTodos();
        }
    }

    private void handleVoiceMessage(Message message, Mode mode) {
        long chatId = message.getChatId();
        if (mode != Mode.ADDING_TODO && mode != Mode.ADDING_REGULAR) {
            send(chatId, "Сначала нажми кнопку добавления дела, потом пришли голосом.", mainMenuKeyboard());
            return;
        }

        try {
            String text = transcribeVoice(message.getVoice());
            if (text == null || text.isBlank()) {
                send(chatId, "Не смог распознать голос. Попробуй ещё раз.", mainMenuKeyboard());
                return;
            }

            String normalizedText = text.trim();
            if (mode == Mode.ADDING_REGULAR) {
                addRegular(normalizedText);
            } else {
                addTodo(normalizedText);
            }
            chatModes.put(chatId, Mode.IDLE);
            send(chatId,
                    (mode == Mode.ADDING_REGULAR ? "Добавил регулярное дело по голосу: " : "Добавил по голосу: ") + normalizedText,
                    mode == Mode.ADDING_REGULAR ? regularMenuKeyboard() : mainMenuKeyboard());
        } catch (Exception e) {
            String reason = e.getMessage();
            if (reason == null || reason.isBlank()) {
                reason = e.getClass().getSimpleName();
            }
            send(chatId, "Не смог распознать голос: " + reason + ". Проверь модель Vosk и попробуй ещё раз.", mainMenuKeyboard());
        }
    }

    private String transcribeVoice(Voice voice) throws Exception {
        File telegramFile = telegramClient.execute(GetFile.builder()
                .fileId(voice.getFileId())
                .build());
        if (telegramFile.getFilePath() == null || telegramFile.getFilePath().isBlank()) {
            throw new IllegalStateException("Telegram did not return voice file path");
        }

        Path downloadedVoice = downloadTelegramVoice(telegramFile.getFilePath());
        try {
            Path convertedVoice = convertVoiceToPcm(downloadedVoice);
            try {
                return transcribeWithVosk(convertedVoice);
            } finally {
                Files.deleteIfExists(convertedVoice);
            }
        } finally {
            Files.deleteIfExists(downloadedVoice);
        }
    }

    private Path downloadTelegramVoice(String filePath) throws IOException, InterruptedException {
        Files.createDirectories(TEMP_DIR);
        Path destination = Files.createTempFile(TEMP_DIR, "voice-", ".ogg");
        String telegramFileUrl = "https://api.telegram.org/file/bot" + botToken + "/" + filePath;

        HttpRequest request = HttpRequest.newBuilder(URI.create(telegramFileUrl))
                .GET()
                .build();
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() >= 300) {
            throw new IOException("Telegram file download failed with status " + response.statusCode());
        }

        Files.write(destination, response.body());
        return destination;
    }

    private Path convertVoiceToPcm(Path sourceFile) throws IOException, InterruptedException {
        Files.createDirectories(TEMP_DIR);
        Path destination = Files.createTempFile(TEMP_DIR, "voice-", ".pcm");

        Process process = new ProcessBuilder(
                "ffmpeg",
                "-y",
                "-i",
                sourceFile.toAbsolutePath().toString(),
                "-ar",
                "16000",
                "-ac",
                "1",
                "-f",
                "s16le",
                destination.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();

        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            Files.deleteIfExists(destination);
            throw new IOException("ffmpeg conversion failed: " + output.trim());
        }

        return destination;
    }

    private String transcribeWithVosk(Path pcmAudioFile) throws IOException {
        byte[] audio = Files.readAllBytes(pcmAudioFile);
        try (Recognizer recognizer = new Recognizer(voskModel, 16000.0f)) {
            boolean accepted = recognizer.acceptWaveForm(audio, audio.length);
            String result = accepted ? recognizer.getResult() : recognizer.getFinalResult();
            String transcript = extractJsonString(result, "text");
            if (transcript == null || transcript.isBlank()) {
                throw new IOException("Vosk returned empty transcript");
            }
            return transcript.trim();
        }
    }

    private LocalTime toServerTime(LocalTime userTime) {
        ZonedDateTime userDateTime = userTime.atDate(LocalDate.now(USER_ZONE)).atZone(USER_ZONE);
        return userDateTime.withZoneSameInstant(SERVER_ZONE).toLocalTime();
    }

    private LocalTime toUserTime(LocalTime serverTime) {
        ZonedDateTime serverDateTime = serverTime.atDate(LocalDate.now(SERVER_ZONE)).atZone(SERVER_ZONE);
        return serverDateTime.withZoneSameInstant(USER_ZONE).toLocalTime();
    }

    private String describeUserTime(LocalTime serverTime) {
        return toUserTime(serverTime).format(TIME_FORMAT);
    }

    private Model loadVoskModel() {
        Path modelPath = resolveVoskModelPath();
        if (Files.notExists(modelPath)) {
            try {
                downloadAndUnpackVoskModel(modelPath);
            } catch (Exception e) {
                throw new RuntimeException("Не смог загрузить модель Vosk", e);
            }
        }
        try {
            return new Model(modelPath.toString());
        } catch (IOException e) {
            throw new RuntimeException("Не смог открыть модель Vosk", e);
        }
    }

    private Path resolveVoskModelPath() {
        String configuredPath = System.getenv("VOSK_MODEL_PATH");
        if (configuredPath != null && !configuredPath.isBlank()) {
            return Path.of(configuredPath);
        }
        return DEFAULT_VOSK_MODEL_PATH;
    }

    private void downloadAndUnpackVoskModel(Path modelPath) throws IOException, InterruptedException {
        String modelUrl = firstEnv("VOSK_MODEL_URL", "VOSK_MODEL_DOWNLOAD_URL");
        if (modelUrl == null || modelUrl.isBlank()) {
            modelUrl = DEFAULT_VOSK_MODEL_URL;
        }

        Path targetDirectory = modelPath.getParent();
        if (targetDirectory == null) {
            targetDirectory = Path.of(".");
        }
        Files.createDirectories(targetDirectory);
        Path zipFile = Files.createTempFile("vosk-model-", ".zip");
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(modelUrl))
                    .GET()
                    .build();
            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() >= 300) {
                throw new IOException("Vosk model download failed with status " + response.statusCode());
            }

            Files.write(zipFile, response.body());
            unpackZip(zipFile, targetDirectory);
        } finally {
            Files.deleteIfExists(zipFile);
        }
    }

    private void unpackZip(Path zipFile, Path targetDirectory) throws IOException {
        try (ZipInputStream inputStream = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = inputStream.getNextEntry()) != null) {
                Path outputPath = targetDirectory.resolve(entry.getName()).normalize();
                if (!outputPath.startsWith(targetDirectory)) {
                    throw new IOException("Bad zip entry: " + entry.getName());
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(outputPath);
                } else {
                    Path parent = outputPath.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    Files.copy(inputStream, outputPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private String extractJsonString(String json, String fieldName) {
        String needle = "\"" + fieldName + "\"";
        int fieldIndex = json.indexOf(needle);
        if (fieldIndex < 0) {
            return null;
        }

        int colonIndex = json.indexOf(':', fieldIndex + needle.length());
        if (colonIndex < 0) {
            return null;
        }

        int startQuote = json.indexOf('"', colonIndex + 1);
        if (startQuote < 0) {
            return null;
        }

        StringBuilder value = new StringBuilder();
        boolean escaped = false;
        for (int i = startQuote + 1; i < json.length(); i++) {
            char current = json.charAt(i);
            if (escaped) {
                value.append(unescapeJsonChar(current, json, i));
                if (current == 'u' && i + 4 < json.length()) {
                    i += 4;
                }
                escaped = false;
                continue;
            }

            if (current == '\\') {
                escaped = true;
                continue;
            }

            if (current == '"') {
                return value.toString();
            }

            value.append(current);
        }

        return null;
    }

    private String unescapeJsonChar(char current, String json, int index) {
        return switch (current) {
            case '"' -> "\"";
            case '\\' -> "\\";
            case '/' -> "/";
            case 'b' -> "\b";
            case 'f' -> "\f";
            case 'n' -> "\n";
            case 'r' -> "\r";
            case 't' -> "\t";
            case 'u' -> {
                if (index + 4 < json.length()) {
                    String hex = json.substring(index + 1, index + 5);
                    yield String.valueOf((char) Integer.parseInt(hex, 16));
                }
                yield "u";
            }
            default -> String.valueOf(current);
        };
    }

    private void addRegular(String regular) {
        synchronized (regulars) {
            regulars.add(regular);
            saveRegulars();
        }
    }

    private void handleRegularDayInput(long chatId, String text) {
        try {
            int day = Integer.parseInt(text);
            if (day < 1 || day > 31) {
                send(chatId, "День должен быть от 1 до 31.", regularSettingsKeyboard());
                return;
            }
            regularsConfig.dayOfMonth = day;
            chatModes.put(chatId, Mode.IDLE);
            saveRegularsSchedule();
            scheduleNextRegularsRollup();
            send(chatId, "День сохранён: " + day, regularSettingsKeyboard());
        } catch (NumberFormatException e) {
            send(chatId, "Нужен номер дня от 1 до 31.", regularSettingsKeyboard());
        }
    }

    private void handleRegularTimeInput(long chatId, String text) {
        try {
            LocalTime userTime = LocalTime.parse(text, TIME_FORMAT);
            regularsConfig.time = toServerTime(userTime);
            chatModes.put(chatId, Mode.IDLE);
            saveRegularsSchedule();
            scheduleNextRegularsRollup();
            send(chatId, "Время сохранено: " + describeUserTime(regularsConfig.time), regularSettingsKeyboard());
        } catch (DateTimeParseException e) {
            send(chatId, "Нужно время в формате HH:MM, например 09:30.", regularSettingsKeyboard());
        }
    }

    private void handleBroadcastTimeInput(long chatId, String text) {
        try {
            BroadcastConfig config = getOrCreateBroadcast(chatId);
            LocalTime userTime = LocalTime.parse(text, TIME_FORMAT);
            config.time = toServerTime(userTime);
            chatModes.put(chatId, Mode.IDLE);
            saveBroadcasts();
            rescheduleBroadcast(chatId);
            send(chatId, "Время рассылки сохранено: " + describeUserTime(config.time), broadcastMenuKeyboard(chatId));
        } catch (DateTimeParseException e) {
            send(chatId, "Нужно время в формате HH:MM, например 09:30.", broadcastMenuKeyboard(chatId));
        }
    }

    private void handleBroadcastUserInput(long chatId, String text) {
        BroadcastConfig config = getOrCreateBroadcast(chatId);
        String username = normalizeUsername(text);
        Long userChatId = usersByUsername.get(username);
        if (userChatId == null) {
            send(chatId, "Пользователь не найден. Он должен сначала написать боту в личку и нажать /start.", broadcastMenuKeyboard(chatId));
            return;
        }

        config.usernames.add(username);
        config.userChatIds.put(username, userChatId);
        chatModes.put(chatId, Mode.IDLE);
        saveBroadcasts();
        rescheduleBroadcast(chatId);
        send(chatId, "Добавил @" + username + " в рассылку этого чата.", broadcastMenuKeyboard(chatId));
    }

    private void handleCallback(CallbackQuery callbackQuery) {
        if (callbackQuery == null || callbackQuery.getData() == null || callbackQuery.getMessage() == null) {
            return;
        }

        long chatId = callbackQuery.getMessage().getChatId();
        String data = callbackQuery.getData();

        try {
            telegramClient.execute(AnswerCallbackQuery.builder()
                    .callbackQueryId(callbackQuery.getId())
                    .build());
        } catch (TelegramApiException e) {
            throw new RuntimeException("Не смог подтвердить нажатие кнопки", e);
        }

        if ("HOME".equals(data)) {
            chatModes.put(chatId, Mode.IDLE);
            send(chatId, "Главное меню.", mainMenuKeyboard());
            return;
        }

        if (data.startsWith("DEL:")) {
            handleTodoDeleteCallback(chatId, data);
            return;
        }

        if (data.startsWith("REG:DEL:")) {
            handleRegularDeleteCallback(chatId, data);
            return;
        }

        if (data.startsWith("BCAST:DELUSER:")) {
            String username = normalizeUsername(data.substring("BCAST:DELUSER:".length()));
            BroadcastConfig config = getOrCreateBroadcast(chatId);
            config.usernames.remove(username);
            config.userChatIds.remove(username);
            saveBroadcasts();
            rescheduleBroadcast(chatId);
            send(chatId, "Удалил @" + username + " из рассылки этого чата.", broadcastUsersKeyboard(chatId));
            return;
        }

        switch (data) {
            case "BCAST:TOGGLE" -> {
                BroadcastConfig config = getOrCreateBroadcast(chatId);
                config.enabled = !config.enabled;
                saveBroadcasts();
                rescheduleBroadcast(chatId);
                send(chatId, broadcastStatusText(chatId), broadcastMenuKeyboard(chatId));
            }
            case "BCAST:TIME" -> {
                chatModes.put(chatId, Mode.SETTING_BROADCAST_TIME);
                send(chatId, "Напиши новое время в формате HH:MM.", broadcastMenuKeyboard(chatId));
            }
            case "BCAST:ADD_USER" -> {
                chatModes.put(chatId, Mode.ADDING_BROADCAST_USER);
                send(chatId, "Отправь @username пользователя. Он должен уже написать боту в личку и нажать /start.", broadcastMenuKeyboard(chatId));
            }
            case "BCAST:LIST_USERS" -> send(chatId, broadcastUsersText(chatId), broadcastUsersKeyboard(chatId));
            case "BCAST:SHOW" -> send(chatId, broadcastStatusText(chatId), broadcastMenuKeyboard(chatId));
            case "REG:MENU" -> send(chatId, buildRegularSettingsText(), regularSettingsKeyboard());
            case "REG:ADD" -> {
                chatModes.put(chatId, Mode.ADDING_REGULAR);
                send(chatId, "Напиши регулярное дело текстом или пришли голосом.", regularMenuKeyboard());
            }
            case "REG:LIST" -> send(chatId, buildRegularsText(), regularTasksKeyboard());
            case "REG:SET_DAY" -> {
                chatModes.put(chatId, Mode.SETTING_REGULAR_DAY);
                send(chatId, "Напиши день месяца от 1 до 31.", regularSettingsKeyboard());
            }
            case "REG:SET_TIME" -> {
                chatModes.put(chatId, Mode.SETTING_REGULAR_TIME);
                send(chatId, "Напиши время в формате HH:MM.", regularSettingsKeyboard());
            }
            default -> {
            }
        }
    }

    private void handleTodoDeleteCallback(long chatId, String data) {
        int index = Integer.parseInt(data.substring(4));
        synchronized (todos) {
            if (index < 0 || index >= todos.size()) {
                send(chatId, "Эта задача уже удалена.", todoListKeyboard());
                return;
            }

            String removed = todos.remove(index);
            saveTodos();
            send(chatId, "Удалил: " + removed, todoListKeyboard());
        }
    }

    private void handleRegularDeleteCallback(long chatId, String data) {
        int index = Integer.parseInt(data.substring("REG:DEL:".length()));
        synchronized (regulars) {
            if (index < 0 || index >= regulars.size()) {
                send(chatId, "Это регулярное дело уже удалено.", regularTasksKeyboard());
                return;
            }

            String removed = regulars.remove(index);
            saveRegulars();
            send(chatId, "Удалил регулярное дело: " + removed, regularTasksKeyboard());
        }
    }

    private String buildTodoList() {
        synchronized (todos) {
            if (todos.isEmpty()) {
                return "Список дел пуст.";
            }

            StringBuilder builder = new StringBuilder("Список дел:\n");
            for (int i = 0; i < todos.size(); i++) {
                builder.append(i + 1).append(". ").append(todos.get(i)).append('\n');
            }
            return builder.toString();
        }
    }

    private String buildRegularsText() {
        synchronized (regulars) {
            StringBuilder builder = new StringBuilder();
            builder.append("Регулярные дела:\n");
            if (regulars.isEmpty()) {
                builder.append("Список пуст.\n");
            } else {
                for (int i = 0; i < regulars.size(); i++) {
                    builder.append(i + 1).append(". ").append(regulars.get(i)).append('\n');
                }
            }
            builder.append("\nАвтодобавление: каждый ")
                    .append(regularsConfig.dayOfMonth)
                    .append(" день месяца в ")
                    .append(describeUserTime(regularsConfig.time));
            return builder.toString();
        }
    }

    private String buildRegularSettingsText() {
        return "Настройки регулярных дел:\n"
                + "День месяца: " + regularsConfig.dayOfMonth + "\n"
                + "Время: " + describeUserTime(regularsConfig.time) + "\n"
                + "В этот день и время регулярные дела будут добавляться в основной список.";
    }

    private String regularSectionText() {
        return "Регулярные дела:\n"
                + "Здесь можно добавить регулярные дела и открыть отдельные настройки дня и времени их автодобавления.";
    }

    private void ensureDatabaseSchema() {
        try (Connection connection = openConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS todos (
                        position INTEGER PRIMARY KEY,
                        text TEXT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS regulars (
                        position INTEGER PRIMARY KEY,
                        text TEXT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS regular_schedule (
                        id INTEGER PRIMARY KEY,
                        day_of_month INTEGER NOT NULL,
                        time_value VARCHAR(5) NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS users (
                        username TEXT PRIMARY KEY,
                        chat_id BIGINT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS broadcasts (
                        chat_id BIGINT PRIMARY KEY,
                        enabled BOOLEAN NOT NULL,
                        time_value VARCHAR(5) NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS broadcast_users (
                        chat_id BIGINT NOT NULL,
                        username TEXT NOT NULL,
                        PRIMARY KEY (chat_id, username)
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS app_meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """);
        } catch (Exception e) {
            throw new RuntimeException("Не смог подготовить базу данных", e);
        }
    }

    private void migrateLegacyTimeSettingsIfNeeded() {
        try (Connection connection = openConnection()) {
            if (isTimeMigrationDone(connection)) {
                return;
            }

            connection.setAutoCommit(false);
            try (PreparedStatement selectRegularSchedule = connection.prepareStatement("SELECT id, day_of_month, time_value FROM regular_schedule WHERE id = 1");
                 PreparedStatement upsertRegularSchedule = connection.prepareStatement("""
                         INSERT INTO regular_schedule (id, day_of_month, time_value)
                         VALUES (1, ?, ?)
                         ON CONFLICT (id) DO UPDATE SET
                             day_of_month = EXCLUDED.day_of_month,
                             time_value = EXCLUDED.time_value
                         """);
                 Statement selectBroadcasts = connection.createStatement();
                 PreparedStatement updateBroadcast = connection.prepareStatement("""
                         INSERT INTO broadcasts (chat_id, enabled, time_value)
                         VALUES (?, ?, ?)
                         ON CONFLICT (chat_id) DO UPDATE SET
                             enabled = EXCLUDED.enabled,
                             time_value = EXCLUDED.time_value
                         """);
                 PreparedStatement markMeta = connection.prepareStatement("""
                         INSERT INTO app_meta (key, value)
                         VALUES ('time_settings_migrated_to_server', 'true')
                         ON CONFLICT (key) DO UPDATE SET
                             value = EXCLUDED.value
                         """)) {

                try (ResultSet regularSchedule = selectRegularSchedule.executeQuery()) {
                    if (regularSchedule.next()) {
                        int dayOfMonth = regularSchedule.getInt("day_of_month");
                        LocalTime serverTime = toServerTime(LocalTime.parse(regularSchedule.getString("time_value"), TIME_FORMAT));
                        upsertRegularSchedule.setInt(1, dayOfMonth);
                        upsertRegularSchedule.setString(2, serverTime.format(TIME_FORMAT));
                        upsertRegularSchedule.executeUpdate();
                    }
                }

                try (ResultSet resultSet = selectBroadcasts.executeQuery("SELECT chat_id, enabled, time_value FROM broadcasts")) {
                    while (resultSet.next()) {
                        long chatId = resultSet.getLong("chat_id");
                        boolean enabled = resultSet.getBoolean("enabled");
                        LocalTime serverTime = toServerTime(LocalTime.parse(resultSet.getString("time_value"), TIME_FORMAT));
                        updateBroadcast.setLong(1, chatId);
                        updateBroadcast.setBoolean(2, enabled);
                        updateBroadcast.setString(3, serverTime.format(TIME_FORMAT));
                        updateBroadcast.addBatch();
                    }
                    updateBroadcast.executeBatch();
                }

                markMeta.executeUpdate();
                connection.commit();
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception rollbackException) {
                    e.addSuppressed(rollbackException);
                }
                throw e;
            }
        } catch (Exception e) {
            throw new RuntimeException("Не смог обновить старые настройки времени", e);
        }
    }

    private boolean isTimeMigrationDone(Connection connection) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT value FROM app_meta WHERE key = 'time_settings_migrated_to_server'");
             ResultSet resultSet = statement.executeQuery()) {
            return resultSet.next() && "true".equalsIgnoreCase(resultSet.getString("value"));
        }
    }

    private void loadTodos() {
        synchronized (todos) {
            todos.clear();
            try (Connection connection = openConnection();
                 PreparedStatement statement = connection.prepareStatement("SELECT text FROM todos ORDER BY position");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    todos.add(resultSet.getString("text"));
                }
            } catch (Exception e) {
                throw new RuntimeException("Не смог прочитать список дел из базы", e);
            }
        }
    }

    private void saveTodos() {
        synchronized (todos) {
            try (Connection connection = openConnection()) {
                connection.setAutoCommit(false);
                try (Statement deleteStatement = connection.createStatement()) {
                    deleteStatement.executeUpdate("DELETE FROM todos");
                }
                try (PreparedStatement insertStatement = connection.prepareStatement("INSERT INTO todos (position, text) VALUES (?, ?)")) {
                    for (int i = 0; i < todos.size(); i++) {
                        insertStatement.setInt(1, i);
                        insertStatement.setString(2, todos.get(i));
                        insertStatement.addBatch();
                    }
                    insertStatement.executeBatch();
                }
                connection.commit();
            } catch (Exception e) {
                throw new RuntimeException("Не смог сохранить список дел в базу", e);
            }
        }
    }

    private void loadRegulars() {
        synchronized (regulars) {
            regulars.clear();
            try (Connection connection = openConnection();
                 PreparedStatement statement = connection.prepareStatement("SELECT text FROM regulars ORDER BY position");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    regulars.add(resultSet.getString("text"));
                }
            } catch (Exception e) {
                throw new RuntimeException("Не смог прочитать регулярные дела из базы", e);
            }
        }
    }

    private void saveRegulars() {
        synchronized (regulars) {
            try (Connection connection = openConnection()) {
                connection.setAutoCommit(false);
                try (Statement deleteStatement = connection.createStatement()) {
                    deleteStatement.executeUpdate("DELETE FROM regulars");
                }
                try (PreparedStatement insertStatement = connection.prepareStatement("INSERT INTO regulars (position, text) VALUES (?, ?)")) {
                    for (int i = 0; i < regulars.size(); i++) {
                        insertStatement.setInt(1, i);
                        insertStatement.setString(2, regulars.get(i));
                        insertStatement.addBatch();
                    }
                    insertStatement.executeBatch();
                }
                connection.commit();
            } catch (Exception e) {
                throw new RuntimeException("Не смог сохранить регулярные дела в базу", e);
            }
        }
    }

    private void loadRegularsSchedule() {
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT day_of_month, time_value FROM regular_schedule WHERE id = 1");
             ResultSet resultSet = statement.executeQuery()) {
            if (resultSet.next()) {
                regularsConfig.dayOfMonth = resultSet.getInt("day_of_month");
                regularsConfig.time = LocalTime.parse(resultSet.getString("time_value"), TIME_FORMAT);
            }
        } catch (Exception e) {
            throw new RuntimeException("Не смог прочитать настройки регулярных дел из базы", e);
        }
    }

    private void saveRegularsSchedule() {
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO regular_schedule (id, day_of_month, time_value)
                     VALUES (1, ?, ?)
                     ON CONFLICT (id) DO UPDATE SET
                         day_of_month = EXCLUDED.day_of_month,
                         time_value = EXCLUDED.time_value
                     """)) {
            statement.setInt(1, regularsConfig.dayOfMonth);
            statement.setString(2, regularsConfig.time.format(TIME_FORMAT));
            statement.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException("Не смог сохранить настройки регулярных дел в базу", e);
        }
    }

    private void loadUsers() {
        usersByUsername.clear();
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT username, chat_id FROM users");
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                usersByUsername.put(normalizeUsername(resultSet.getString("username")), resultSet.getLong("chat_id"));
            }
        } catch (Exception e) {
            throw new RuntimeException("Не смог прочитать пользователей из базы", e);
        }
    }

    private void saveUsers() {
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try (Statement deleteStatement = connection.createStatement()) {
                deleteStatement.executeUpdate("DELETE FROM users");
            }
            try (PreparedStatement insertStatement = connection.prepareStatement("INSERT INTO users (username, chat_id) VALUES (?, ?)")) {
                for (Map.Entry<String, Long> entry : usersByUsername.entrySet()) {
                    insertStatement.setString(1, entry.getKey());
                    insertStatement.setLong(2, entry.getValue());
                    insertStatement.addBatch();
                }
                insertStatement.executeBatch();
            }
            connection.commit();
        } catch (Exception e) {
            throw new RuntimeException("Не смог сохранить пользователей в базу", e);
        }
    }

    private void loadBroadcasts() {
        broadcasts.clear();
        BroadcastConfig globalBroadcast = new BroadcastConfig();
        broadcasts.put(GLOBAL_BROADCAST_CHAT_ID, globalBroadcast);
        boolean initializedFromRow = false;
        boolean needsNormalization = false;
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT chat_id, enabled, time_value FROM broadcasts ORDER BY chat_id");
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                long chatId = resultSet.getLong("chat_id");
                if (!initializedFromRow || chatId == GLOBAL_BROADCAST_CHAT_ID) {
                    globalBroadcast.enabled = resultSet.getBoolean("enabled");
                    globalBroadcast.time = LocalTime.parse(resultSet.getString("time_value"), TIME_FORMAT);
                    initializedFromRow = true;
                }
                if (chatId != GLOBAL_BROADCAST_CHAT_ID) {
                    needsNormalization = true;
                }
            }
        } catch (Exception e) {
            throw new RuntimeException("Не смог прочитать настройки рассылки из базы", e);
        }

        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT chat_id, username FROM broadcast_users ORDER BY chat_id, username");
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                String username = normalizeUsername(resultSet.getString("username"));
                if (!username.isBlank()) {
                    globalBroadcast.usernames.add(username);
                }
                if (resultSet.getLong("chat_id") != GLOBAL_BROADCAST_CHAT_ID) {
                    needsNormalization = true;
                }
            }
        } catch (Exception e) {
            throw new RuntimeException("Не смог прочитать получателей рассылки из базы", e);
        }

        rehydrateBroadcastRecipients();
        if (needsNormalization) {
            saveBroadcasts();
        }
    }

    private void rehydrateBroadcastRecipients() {
        for (BroadcastConfig config : broadcasts.values()) {
            config.userChatIds.clear();
            for (String username : config.usernames) {
                Long chatId = usersByUsername.get(username);
                if (chatId != null) {
                    config.userChatIds.put(username, chatId);
                }
            }
        }
    }

    private Connection openConnection() throws Exception {
        String explicitJdbcUrl = System.getenv("JDBC_DATABASE_URL");
        if (explicitJdbcUrl != null && !explicitJdbcUrl.isBlank()) {
            return DriverManager.getConnection(explicitJdbcUrl);
        }

        String databaseUrl = System.getenv("DATABASE_URL");
        if (databaseUrl != null && !databaseUrl.isBlank()) {
            DatabaseConnectionInfo info = parseDatabaseUrl(databaseUrl);
            if (info.user != null && info.password != null) {
                return DriverManager.getConnection(info.jdbcUrl, info.user, info.password);
            }
            return DriverManager.getConnection(info.jdbcUrl);
        }

        String host = firstEnv("PGHOST", "POSTGRES_HOST");
        String port = firstEnv("PGPORT", "POSTGRES_PORT");
        String database = firstEnv("PGDATABASE", "POSTGRES_DB");
        String user = firstEnv("PGUSER", "POSTGRES_USER");
        String password = firstEnv("PGPASSWORD", "POSTGRES_PASSWORD");
        if (host == null || port == null || database == null || user == null || password == null) {
            throw new IllegalStateException("Set Railway Postgres environment variables");
        }
        String jdbcUrl = "jdbc:postgresql://" + host + ":" + port + "/" + database;
        return DriverManager.getConnection(jdbcUrl, user, password);
    }

    private DatabaseConnectionInfo parseDatabaseUrl(String databaseUrl) throws URISyntaxException {
        String normalized = databaseUrl.trim();
        if (!normalized.contains("://") && normalized.contains("@")) {
            int atIndex = normalized.indexOf('@');
            int colonIndex = normalized.indexOf(':');
            if (colonIndex > 0 && colonIndex < atIndex) {
                String scheme = normalized.substring(0, colonIndex);
                String rest = normalized.substring(colonIndex + 1);
                normalized = scheme + "://" + rest;
            }
        }

        URI uri = new URI(normalized);
        String user = null;
        String password = null;
        if (uri.getUserInfo() != null) {
            String[] parts = uri.getUserInfo().split(":", 2);
            user = parts[0];
            if (parts.length == 2) {
                password = parts[1];
            }
        }

        if (normalized.startsWith("postgres://")) {
            normalized = "jdbc:postgresql://" + normalized.substring("postgres://".length());
        } else if (normalized.startsWith("postgresql://")) {
            normalized = "jdbc:postgresql://" + normalized.substring("postgresql://".length());
        } else if (normalized.startsWith("jdbc:postgresql://")) {
            // already in JDBC form
        } else if (normalized.startsWith("jdbc:postgres://")) {
            normalized = "jdbc:postgresql://" + normalized.substring("jdbc:postgres://".length());
        }
        return new DatabaseConnectionInfo(normalized, user, password);
    }

    private String firstEnv(String primary, String fallback) {
        String value = System.getenv(primary);
        if (value != null && !value.isBlank()) {
            return value;
        }
        value = System.getenv(fallback);
        if (value != null && !value.isBlank()) {
            return value;
        }
        return null;
    }

    private static final class DatabaseConnectionInfo {
        private final String jdbcUrl;
        private final String user;
        private final String password;

        private DatabaseConnectionInfo(String jdbcUrl, String user, String password) {
            this.jdbcUrl = jdbcUrl;
            this.user = user;
            this.password = password;
        }
    }

    private void saveBroadcasts() {
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try (Statement deleteBroadcastUsers = connection.createStatement()) {
                deleteBroadcastUsers.executeUpdate("DELETE FROM broadcast_users");
            }
            try (Statement deleteBroadcasts = connection.createStatement()) {
                deleteBroadcasts.executeUpdate("DELETE FROM broadcasts");
            }
            try (PreparedStatement insertBroadcast = connection.prepareStatement("INSERT INTO broadcasts (chat_id, enabled, time_value) VALUES (?, ?, ?)");
                 PreparedStatement insertUser = connection.prepareStatement("INSERT INTO broadcast_users (chat_id, username) VALUES (?, ?)")) {
                BroadcastConfig config = broadcasts.computeIfAbsent(GLOBAL_BROADCAST_CHAT_ID, ignored -> new BroadcastConfig());
                insertBroadcast.setLong(1, GLOBAL_BROADCAST_CHAT_ID);
                insertBroadcast.setBoolean(2, config.enabled);
                insertBroadcast.setString(3, config.time.format(TIME_FORMAT));
                insertBroadcast.addBatch();

                for (String username : config.usernames) {
                    insertUser.setLong(1, GLOBAL_BROADCAST_CHAT_ID);
                    insertUser.setString(2, username);
                    insertUser.addBatch();
                }
                insertBroadcast.executeBatch();
                insertUser.executeBatch();
            }
            connection.commit();
        } catch (Exception e) {
            throw new RuntimeException("Не смог сохранить настройки рассылки в базу", e);
        }
    }

    private BroadcastConfig getOrCreateBroadcast(long chatId) {
        return broadcasts.computeIfAbsent(GLOBAL_BROADCAST_CHAT_ID, ignored -> new BroadcastConfig());
    }

    private void rescheduleAllBroadcasts() {
        for (Long chatId : broadcasts.keySet()) {
            rescheduleBroadcast(chatId);
        }
    }

    private void rescheduleBroadcast(long chatId) {
        BroadcastConfig config = getOrCreateBroadcast(chatId);
        if (config == null) {
            return;
        }

        if (config.scheduledBroadcast != null) {
            config.scheduledBroadcast.cancel(false);
        }

        if (!config.enabled || config.usernames.isEmpty()) {
            config.scheduledBroadcast = null;
            return;
        }

        long delayMillis = calculateDelayUntilBroadcast(config.time);
        config.scheduledBroadcast = scheduler.schedule(() -> runBroadcast(chatId), delayMillis, TimeUnit.MILLISECONDS);
    }

    private void scheduleNextRegularsRollup() {
        if (regularsRollupScheduled != null) {
            regularsRollupScheduled.cancel(false);
        }
        long delayMillis = calculateDelayForMonthlyRegulars();
        regularsRollupScheduled = scheduler.schedule(this::runRegularsRollup, delayMillis, TimeUnit.MILLISECONDS);
    }

    private long calculateDelayUntilBroadcast(LocalTime time) {
        ZonedDateTime now = ZonedDateTime.now(SERVER_ZONE);
        ZonedDateTime nextRun = now.withHour(time.getHour())
                .withMinute(time.getMinute())
                .withSecond(0)
                .withNano(0);
        if (!nextRun.isAfter(now)) {
            nextRun = nextRun.plusDays(1);
        }
        return Duration.between(now, nextRun).toMillis();
    }

    private long calculateDelayForMonthlyRegulars() {
        ZonedDateTime now = ZonedDateTime.now(SERVER_ZONE);
        ZonedDateTime nextRun = nextRegularsRun(now);
        return Duration.between(now, nextRun).toMillis();
    }

    private ZonedDateTime nextRegularsRun(ZonedDateTime now) {
        int day = Math.min(regularsConfig.dayOfMonth, now.toLocalDate().lengthOfMonth());
        ZonedDateTime candidate = now.withDayOfMonth(day)
                .withHour(regularsConfig.time.getHour())
                .withMinute(regularsConfig.time.getMinute())
                .withSecond(0)
                .withNano(0);
        if (!candidate.isAfter(now)) {
            ZonedDateTime nextMonth = now.plusMonths(1);
            int nextDay = Math.min(regularsConfig.dayOfMonth, nextMonth.toLocalDate().lengthOfMonth());
            candidate = nextMonth.withDayOfMonth(nextDay)
                    .withHour(regularsConfig.time.getHour())
                    .withMinute(regularsConfig.time.getMinute())
                    .withSecond(0)
                    .withNano(0);
        }
        return candidate;
    }

    private void runRegularsRollup() {
        try {
            List<String> snapshot;
            synchronized (regulars) {
                snapshot = new ArrayList<>(regulars);
            }

            if (!snapshot.isEmpty()) {
                synchronized (todos) {
                    todos.addAll(snapshot);
                    saveTodos();
                }
            }
        } finally {
            scheduleNextRegularsRollup();
        }
    }

    private void runBroadcast(long chatId) {
        try {
            BroadcastConfig config = getOrCreateBroadcast(chatId);
            if (config == null || !config.enabled || config.usernames.isEmpty()) {
                return;
            }

            StringBuilder text = new StringBuilder("Рассылка списка дел:\n");
            if (!config.usernames.isEmpty()) {
                text.append("Для: ");
                for (String username : config.usernames) {
                    text.append('@').append(username).append(' ');
                }
                text.append("\n\n");
            }
            text.append(buildTodoList());

            for (String username : config.usernames) {
                Long recipientChatId = usersByUsername.get(username);
                if (recipientChatId != null) {
                    send(recipientChatId, text.toString(), mainMenuKeyboard());
                }
            }
        } finally {
            rescheduleBroadcast(chatId);
        }
    }

    private String broadcastStatusText(long chatId) {
        BroadcastConfig config = getOrCreateBroadcast(chatId);
        return "Общая рассылка:\n"
                + "Статус: " + (config.enabled ? "включена" : "выключена") + "\n"
                + "Время: " + describeUserTime(config.time) + "\n"
                + "Пользователи: " + (config.usernames.isEmpty() ? "пока нет" : String.join(", ", config.usernames));
    }

    private String broadcastUsersText(long chatId) {
        BroadcastConfig config = getOrCreateBroadcast(chatId);
        if (config.usernames.isEmpty()) {
            return "Пользователи общей рассылки: пока нет.";
        }
        return "Пользователи общей рассылки:\n" + String.join("\n", formatUsernames(config.usernames));
    }

    private ReplyKeyboardMarkup mainMenuKeyboard() {
        KeyboardRow firstRow = new KeyboardRow();
        firstRow.add(new KeyboardButton(ADD_BUTTON));

        KeyboardRow secondRow = new KeyboardRow();
        secondRow.add(new KeyboardButton(LIST_BUTTON));

        KeyboardRow thirdRow = new KeyboardRow();
        thirdRow.add(new KeyboardButton(REGULAR_BUTTON));

        KeyboardRow fourthRow = new KeyboardRow();
        fourthRow.add(new KeyboardButton(BROADCAST_BUTTON));

        ReplyKeyboardMarkup keyboard = new ReplyKeyboardMarkup(List.of(firstRow, secondRow, thirdRow, fourthRow));
        keyboard.setResizeKeyboard(true);
        keyboard.setSelective(false);
        return keyboard;
    }

    private ReplyKeyboardMarkup regularMenuKeyboard() {
        KeyboardRow firstRow = new KeyboardRow();
        firstRow.add(new KeyboardButton("Добавить регулярное дело"));

        KeyboardRow secondRow = new KeyboardRow();
        secondRow.add(new KeyboardButton("Список регулярных дел"));

        KeyboardRow thirdRow = new KeyboardRow();
        thirdRow.add(new KeyboardButton("Настройки регулярных дел"));

        KeyboardRow fourthRow = new KeyboardRow();
        fourthRow.add(new KeyboardButton(HOME_BUTTON));

        ReplyKeyboardMarkup keyboard = new ReplyKeyboardMarkup(List.of(firstRow, secondRow, thirdRow, fourthRow));
        keyboard.setResizeKeyboard(true);
        keyboard.setSelective(false);
        return keyboard;
    }

    private InlineKeyboardMarkup todoListKeyboard() {
        List<InlineKeyboardRow> rows = new ArrayList<>();

        synchronized (todos) {
            for (int i = 0; i < todos.size(); i++) {
                String todo = todos.get(i);
                InlineKeyboardRow row = new InlineKeyboardRow();
                row.add(InlineKeyboardButton.builder()
                        .text(deleteButtonLabel(i, todo))
                        .callbackData("DEL:" + i)
                        .build());
                rows.add(row);
            }
        }

        rows.add(homeRow());
        return new InlineKeyboardMarkup(rows);
    }

    private InlineKeyboardMarkup regularTasksKeyboard() {
        List<InlineKeyboardRow> rows = new ArrayList<>();

        synchronized (regulars) {
            for (int i = 0; i < regulars.size(); i++) {
                String regular = regulars.get(i);
                InlineKeyboardRow row = new InlineKeyboardRow();
                row.add(InlineKeyboardButton.builder()
                        .text(deleteButtonLabel(i, regular))
                        .callbackData("REG:DEL:" + i)
                        .build());
                rows.add(row);
            }
        }

        rows.add(homeRow());
        return new InlineKeyboardMarkup(rows);
    }

    private InlineKeyboardMarkup broadcastMenuKeyboard(long chatId) {
        BroadcastConfig config = getOrCreateBroadcast(chatId);
        List<InlineKeyboardRow> rows = new ArrayList<>();

        InlineKeyboardRow firstRow = new InlineKeyboardRow();
        firstRow.add(InlineKeyboardButton.builder()
                .text(config.enabled ? "Выключить" : "Включить")
                .callbackData("BCAST:TOGGLE")
                .build());
        firstRow.add(InlineKeyboardButton.builder()
                .text("Время")
                .callbackData("BCAST:TIME")
                .build());
        rows.add(firstRow);

        InlineKeyboardRow secondRow = new InlineKeyboardRow();
        secondRow.add(InlineKeyboardButton.builder()
                .text("Добавить пользователя")
                .callbackData("BCAST:ADD_USER")
                .build());
        rows.add(secondRow);

        InlineKeyboardRow thirdRow = new InlineKeyboardRow();
        thirdRow.add(InlineKeyboardButton.builder()
                .text("Список пользователей")
                .callbackData("BCAST:LIST_USERS")
                .build());
        rows.add(thirdRow);

        InlineKeyboardRow fourthRow = new InlineKeyboardRow();
        fourthRow.add(InlineKeyboardButton.builder()
                .text("Показать")
                .callbackData("BCAST:SHOW")
                .build());
        rows.add(fourthRow);

        rows.add(homeRow());
        return new InlineKeyboardMarkup(rows);
    }

    private InlineKeyboardMarkup broadcastUsersKeyboard(long chatId) {
        BroadcastConfig config = getOrCreateBroadcast(chatId);
        List<InlineKeyboardRow> rows = new ArrayList<>();
        List<String> usernames = new ArrayList<>(config.usernames);
        Collections.sort(usernames);

        for (String username : usernames) {
            InlineKeyboardRow row = new InlineKeyboardRow();
            row.add(InlineKeyboardButton.builder()
                    .text("Удалить @" + username)
                    .callbackData("BCAST:DELUSER:" + username)
                    .build());
            rows.add(row);
        }

        if (rows.isEmpty()) {
            InlineKeyboardRow row = new InlineKeyboardRow();
            row.add(InlineKeyboardButton.builder()
                    .text("Пусто")
                    .callbackData("BCAST:LIST_USERS")
                    .build());
            rows.add(row);
        }

        rows.add(homeRow());
        return new InlineKeyboardMarkup(rows);
    }

    private InlineKeyboardMarkup regularSettingsKeyboard() {
        List<InlineKeyboardRow> rows = new ArrayList<>();

        InlineKeyboardRow firstRow = new InlineKeyboardRow();
        firstRow.add(InlineKeyboardButton.builder()
                .text("День месяца")
                .callbackData("REG:SET_DAY")
                .build());
        firstRow.add(InlineKeyboardButton.builder()
                .text("Время")
                .callbackData("REG:SET_TIME")
                .build());
        rows.add(firstRow);

        InlineKeyboardRow secondRow = new InlineKeyboardRow();
        secondRow.add(InlineKeyboardButton.builder()
                .text("Показать")
                .callbackData("REG:MENU")
                .build());
        rows.add(secondRow);

        rows.add(homeRow());
        return new InlineKeyboardMarkup(rows);
    }

    private InlineKeyboardRow homeRow() {
        InlineKeyboardRow row = new InlineKeyboardRow();
        row.add(InlineKeyboardButton.builder()
                .text(HOME_BUTTON)
                .callbackData("HOME")
                .build());
        return row;
    }

    private String deleteButtonLabel(int index, String text) {
        return "Удалить " + (index + 1) + ": " + shorten(text, 60);
    }

    private String shorten(String text, int maxLength) {
        if (text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength - 3) + "...";
    }

    private String normalizeUsername(String username) {
        String cleaned = username.trim();
        if (cleaned.startsWith("@")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned.toLowerCase();
    }

    private List<String> formatUsernames(Set<String> usernames) {
        List<String> formatted = new ArrayList<>();
        for (String username : usernames) {
            formatted.add("@" + username);
        }
        return formatted;
    }

    private void send(long chatId, String text, ReplyKeyboard keyboard) {
        SendMessage message = SendMessage.builder()
                .chatId(chatId)
                .text(text)
                .replyMarkup(keyboard)
                .build();

        try {
            telegramClient.execute(message);
        } catch (TelegramApiException e) {
            throw new RuntimeException("Не смог отправить сообщение", e);
        }
    }

    private static final class BroadcastConfig {
        private boolean enabled = false;
        private LocalTime time = LocalTime.of(9, 0);
        private final Set<String> usernames = ConcurrentHashMap.newKeySet();
        private final Map<String, Long> userChatIds = new ConcurrentHashMap<>();
        private ScheduledFuture<?> scheduledBroadcast;
    }

    private static final class RegularsConfig {
        private int dayOfMonth = 28;
        private LocalTime time = LocalTime.of(9, 0);
    }

    private enum Mode {
        IDLE,
        ADDING_TODO,
        ADDING_REGULAR,
        SETTING_REGULAR_DAY,
        SETTING_REGULAR_TIME,
        SETTING_BROADCAST_TIME,
        ADDING_BROADCAST_USER
    }
}


