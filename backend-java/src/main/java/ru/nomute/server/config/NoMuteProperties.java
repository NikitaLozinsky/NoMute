package ru.nomute.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Runtime settings for the NoMute Java 21 server.
 */
@ConfigurationProperties(prefix = "nomute")
public record NoMuteProperties(
        String pythonHubUrl,
        String navidromeUrl,
        int navidromePort,
        String publicHubUrl,
        String publicMusicUrl,
        String staticDir,
        String dataDir,
        String musicRoot,
        String nodeName,
        String hubSecretKey,
        String internalSecret,
        String navidromeAdminUser,
        String navidromeAdminPassword,
        String googleClientId,
        String smtpHost,
        int smtpPort,
        String smtpUser,
        String smtpPassword,
        String smtpFrom,
        int emailDailyLimit,
        int emailCodeMinutes,
        int sessionDays,
        int inviteDays,
        String hubDbPath,
        boolean localAuthEnabled,
        boolean localFavoritesEnabled,
        boolean localEventsEnabled,
        boolean localSearchHistoryEnabled,
        boolean localDislikesEnabled
) {
    public NoMuteProperties {
        if (pythonHubUrl == null || pythonHubUrl.isBlank()) pythonHubUrl = "http://127.0.0.1:18080";
        if (navidromeUrl == null || navidromeUrl.isBlank()) navidromeUrl = "http://127.0.0.1:4533";
        if (navidromePort <= 0) navidromePort = 4533;
        if (staticDir == null || staticDir.isBlank()) staticDir = "../hub/app/static";
        if (dataDir == null || dataDir.isBlank()) dataDir = "../.local/java-server";
        if (musicRoot == null || musicRoot.isBlank()) musicRoot = "../.local/music";
        if (nodeName == null || nodeName.isBlank()) nodeName = "NoMute PC Server";
        if (hubSecretKey == null) hubSecretKey = "";
        if (internalSecret == null) internalSecret = "";
        if (navidromeAdminUser == null) navidromeAdminUser = "";
        if (navidromeAdminPassword == null) navidromeAdminPassword = "";
        if (googleClientId == null) googleClientId = "";
        if (smtpHost == null) smtpHost = "";
        if (smtpPort <= 0) smtpPort = 587;
        if (smtpUser == null) smtpUser = "";
        if (smtpPassword == null) smtpPassword = "";
        if (smtpFrom == null) smtpFrom = "";
        if (emailDailyLimit <= 0) emailDailyLimit = 450;
        if (emailCodeMinutes <= 0) emailCodeMinutes = 15;
        if (sessionDays <= 0) sessionDays = 60;
        if (inviteDays <= 0) inviteDays = 7;
        if (hubDbPath == null) hubDbPath = "";
    }
}
