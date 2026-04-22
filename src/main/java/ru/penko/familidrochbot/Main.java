package ru.penko.familidrochbot;

import org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;

public class Main {
    public static void main(String[] args) {
        String botToken = System.getenv("BOT_TOKEN");
        if (botToken == null || botToken.isBlank()) {
            throw new IllegalStateException("Set BOT_TOKEN environment variable");
        }

        try (TelegramBotsLongPollingApplication app = new TelegramBotsLongPollingApplication()) {
            app.registerBot(botToken, new TodoBot(new OkHttpTelegramClient(botToken), botToken));
            System.out.println("Bot started");
            Thread.currentThread().join();
        } catch (Exception e) {
            throw new RuntimeException("Bot failed to start", e);
        }
    }
}
