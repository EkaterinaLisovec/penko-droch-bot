package ru.penko.familidrochbot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboard;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.KeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.KeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

public class TodoBot implements LongPollingSingleThreadUpdateConsumer {
    private static final String ADD_BUTTON = "Добавить дело";
    private static final String LIST_BUTTON = "Список дел";
    private static final String REGULAR_BUTTON = "Регулярные дела";
    private static final String BROADCAST_BUTTON = "Рассылка";
    private static final String HOME_BUTTON = "Вернуться на главный экран";
    private static final Path TODOS_FILE = Path.of("todos.txt");
    private static final Path REGULARS_FILE = Path.of("regulars.txt");
    private static final Path REGULARS_SCHEDULE_FILE = Path.of("regulars-schedule.txt");
    private static final Path BROADCASTS_FILE = Path.of("broadcasts.txt");
    private static final Path USERS_FILE = Path.of("users.txt");
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private final TelegramClient telegramClient;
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

    public TodoBot(TelegramClient telegramClient) {
        this.telegramClient = telegramClient;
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

        if (!update.hasMessage() || !update.getMessage().hasText()) {
            return;
        }

        Message message = update.getMessage();
        long chatId = message.getChatId();
        String text = message.getText().trim();
        Mode mode = chatModes.getOrDefault(chatId, Mode.IDLE);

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
            regularsConfig.time = LocalTime.parse(text, TIME_FORMAT);
            chatModes.put(chatId, Mode.IDLE);
            saveRegularsSchedule();
            scheduleNextRegularsRollup();
            send(chatId, "Время сохранено: " + regularsConfig.time.format(TIME_FORMAT), regularSettingsKeyboard());
        } catch (DateTimeParseException e) {
            send(chatId, "Нужно время в формате HH:MM, например 09:30.", regularSettingsKeyboard());
        }
    }

    private void handleBroadcastTimeInput(long chatId, String text) {
        try {
            BroadcastConfig config = getOrCreateBroadcast(chatId);
            config.time = LocalTime.parse(text, TIME_FORMAT);
            chatModes.put(chatId, Mode.IDLE);
            saveBroadcasts();
            rescheduleBroadcast(chatId);
            send(chatId, "Время рассылки сохранено: " + config.time.format(TIME_FORMAT), broadcastMenuKeyboard(chatId));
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
                send(chatId, "Напиши регулярное дело одним сообщением.", regularMenuKeyboard());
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
                    .append(regularsConfig.time.format(TIME_FORMAT));
            return builder.toString();
        }
    }

    private String buildRegularSettingsText() {
        return "Настройки регулярных дел:\n"
                + "День месяца: " + regularsConfig.dayOfMonth + "\n"
                + "Время: " + regularsConfig.time.format(TIME_FORMAT) + "\n"
                + "В этот день и время регулярные дела будут добавляться в основной список.";
    }

    private String regularSectionText() {
        return "Регулярные дела:\n"
                + "Здесь можно добавить регулярные дела и открыть отдельные настройки дня и времени их автодобавления.";
    }

    private void loadTodos() {
        if (!Files.exists(TODOS_FILE)) {
            return;
        }

        try {
            todos.addAll(Files.readAllLines(TODOS_FILE, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new RuntimeException("Не смог прочитать файл со списком дел", e);
        }
    }

    private void saveTodos() {
        try {
            Files.write(TODOS_FILE, todos, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Не смог сохранить список дел", e);
        }
    }

    private void loadRegulars() {
        if (!Files.exists(REGULARS_FILE)) {
            return;
        }

        try {
            regulars.addAll(Files.readAllLines(REGULARS_FILE, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new RuntimeException("Не смог прочитать файл регулярных дел", e);
        }
    }

    private void saveRegulars() {
        try {
            Files.write(REGULARS_FILE, regulars, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Не смог сохранить регулярные дела", e);
        }
    }

    private void loadRegularsSchedule() {
        if (!Files.exists(REGULARS_SCHEDULE_FILE)) {
            return;
        }

        try {
            for (String line : Files.readAllLines(REGULARS_SCHEDULE_FILE, StandardCharsets.UTF_8)) {
                if (line.startsWith("day=")) {
                    regularsConfig.dayOfMonth = Integer.parseInt(line.substring("day=".length()));
                } else if (line.startsWith("time=")) {
                    regularsConfig.time = LocalTime.parse(line.substring("time=".length()), TIME_FORMAT);
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Не смог прочитать настройки регулярных дел", e);
        }
    }

    private void saveRegularsSchedule() {
        List<String> lines = List.of(
                "day=" + regularsConfig.dayOfMonth,
                "time=" + regularsConfig.time.format(TIME_FORMAT)
        );

        try {
            Files.write(REGULARS_SCHEDULE_FILE, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Не смог сохранить настройки регулярных дел", e);
        }
    }

    private void loadUsers() {
        if (!Files.exists(USERS_FILE)) {
            return;
        }

        try {
            for (String line : Files.readAllLines(USERS_FILE, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("=", 2);
                if (parts.length == 2) {
                    usersByUsername.put(normalizeUsername(parts[0]), Long.parseLong(parts[1]));
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Не смог прочитать файл пользователей", e);
        }
    }

    private void saveUsers() {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, Long> entry : usersByUsername.entrySet()) {
            lines.add(entry.getKey() + "=" + entry.getValue());
        }

        try {
            Files.write(USERS_FILE, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Не смог сохранить файл пользователей", e);
        }
    }

    private void loadBroadcasts() {
        if (!Files.exists(BROADCASTS_FILE)) {
            return;
        }

        try {
            List<String> lines = Files.readAllLines(BROADCASTS_FILE, StandardCharsets.UTF_8);
            BroadcastConfig current = null;
            Long currentChatId = null;

            for (String line : lines) {
                if (line.isBlank()) {
                    if (currentChatId != null && current != null) {
                        broadcasts.put(currentChatId, current);
                    }
                    current = null;
                    currentChatId = null;
                    continue;
                }

                if (line.startsWith("chat=")) {
                    if (currentChatId != null && current != null) {
                        broadcasts.put(currentChatId, current);
                    }
                    currentChatId = Long.parseLong(line.substring("chat=".length()));
                    current = new BroadcastConfig();
                } else if (current != null && line.startsWith("enabled=")) {
                    current.enabled = Boolean.parseBoolean(line.substring("enabled=".length()));
                } else if (current != null && line.startsWith("time=")) {
                    current.time = LocalTime.parse(line.substring("time=".length()), TIME_FORMAT);
                } else if (current != null && line.startsWith("users=")) {
                    String raw = line.substring("users=".length());
                    if (!raw.isBlank()) {
                        for (String username : raw.split(",")) {
                            String normalized = normalizeUsername(username);
                            if (!normalized.isBlank()) {
                                current.usernames.add(normalized);
                            }
                        }
                    }
                }
            }

            if (currentChatId != null && current != null) {
                broadcasts.put(currentChatId, current);
            }
        } catch (IOException e) {
            throw new RuntimeException("Не смог прочитать настройки рассылки", e);
        }
    }

    private void saveBroadcasts() {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<Long, BroadcastConfig> entry : broadcasts.entrySet()) {
            BroadcastConfig config = entry.getValue();
            lines.add("chat=" + entry.getKey());
            lines.add("enabled=" + config.enabled);
            lines.add("time=" + config.time.format(TIME_FORMAT));
            lines.add("users=" + String.join(",", config.usernames));
            lines.add("");
        }

        try {
            Files.write(BROADCASTS_FILE, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Не смог сохранить настройки рассылки", e);
        }
    }

    private BroadcastConfig getOrCreateBroadcast(long chatId) {
        return broadcasts.computeIfAbsent(chatId, ignored -> new BroadcastConfig());
    }

    private void rescheduleAllBroadcasts() {
        for (Long chatId : broadcasts.keySet()) {
            rescheduleBroadcast(chatId);
        }
    }

    private void rescheduleBroadcast(long chatId) {
        BroadcastConfig config = broadcasts.get(chatId);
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
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime nextRun = now.withHour(time.getHour())
                .withMinute(time.getMinute())
                .withSecond(0)
                .withNano(0);
        if (!nextRun.isAfter(now)) {
            nextRun = nextRun.plusDays(1);
        }
        return Duration.between(now, nextRun).toMillis();
    }

    private long calculateDelayForMonthlyRegulars() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime nextRun = nextRegularsRun(now);
        return Duration.between(now, nextRun).toMillis();
    }

    private LocalDateTime nextRegularsRun(LocalDateTime now) {
        int day = Math.min(regularsConfig.dayOfMonth, now.toLocalDate().lengthOfMonth());
        LocalDateTime candidate = now.withDayOfMonth(day)
                .withHour(regularsConfig.time.getHour())
                .withMinute(regularsConfig.time.getMinute())
                .withSecond(0)
                .withNano(0);
        if (!candidate.isAfter(now)) {
            LocalDateTime nextMonth = now.plusMonths(1);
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
            BroadcastConfig config = broadcasts.get(chatId);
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
        return "Рассылка этого чата:\n"
                + "Статус: " + (config.enabled ? "включена" : "выключена") + "\n"
                + "Время: " + config.time.format(TIME_FORMAT) + "\n"
                + "Пользователи: " + (config.usernames.isEmpty() ? "пока нет" : String.join(", ", config.usernames));
    }

    private String broadcastUsersText(long chatId) {
        BroadcastConfig config = getOrCreateBroadcast(chatId);
        if (config.usernames.isEmpty()) {
            return "Пользователи рассылки: пока нет.";
        }
        return "Пользователи рассылки:\n" + String.join("\n", formatUsernames(config.usernames));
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
