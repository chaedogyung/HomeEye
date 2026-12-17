package com.homeEye.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class CloudflareTunnelManagerTest {

    @Test
    void buildCommandUsesQuickTunnelWhenTokenIsBlank() {
        CloudflareTunnelManager manager = new CloudflareTunnelManager("  ", "", "");

        assertFalse(manager.isNamedTunnel());
        assertEquals(
                List.of("cloudflared.exe", "tunnel", "--url", "http://localhost:8080"),
                manager.buildCommand("cloudflared.exe", 8080));
    }

    @Test
    void buildCommandUsesNamedTunnelWhenTokenIsProvided() {
        CloudflareTunnelManager manager = new CloudflareTunnelManager(
                "eyJhIjoiZHVtbXkifQ==", "https://cctv.example.com", "");

        assertTrue(manager.isNamedTunnel());
        assertEquals(
                List.of("cloudflared.exe", "tunnel", "run", "--token", "eyJhIjoiZHVtbXkifQ=="),
                manager.buildCommand("cloudflared.exe", 8080));
    }

    @Test
    void extractQuickTunnelUrlParsesCloudflaredBannerLine() {
        String line = "2026-12-17T07:54:25Z INF |  https://row-cordless-respect-appointments.trycloudflare.com  |";

        assertEquals(
                Optional.of("https://row-cordless-respect-appointments.trycloudflare.com"),
                CloudflareTunnelManager.extractQuickTunnelUrl(line));
        assertTrue(CloudflareTunnelManager.extractQuickTunnelUrl("no url here").isEmpty());
        assertTrue(CloudflareTunnelManager.extractQuickTunnelUrl(null).isEmpty());
    }

    @Test
    void resolveBinaryChecksConfiguredDirectNestedAndPath(@TempDir Path tempDir) throws IOException {
        Path directTools = tempDir.resolve(".tools").resolve("cloudflared.exe");
        Files.createDirectories(directTools.getParent());
        Files.createFile(directTools);

        assertEquals(
                Optional.of(directTools.toAbsolutePath().normalize().toString()),
                CloudflareTunnelManager.resolveBinary("", tempDir, "", true));

        Path workspaceRoot = tempDir.resolve("workspace");
        Path nestedTools = workspaceRoot.resolve("HomeEye").resolve(".tools").resolve("cloudflared.exe");
        Files.createDirectories(nestedTools.getParent());
        Files.createFile(nestedTools);

        assertEquals(
                Optional.of(nestedTools.toAbsolutePath().normalize().toString()),
                CloudflareTunnelManager.resolveBinary("", workspaceRoot, "", true));

        Path custom = tempDir.resolve("custom").resolve("cloudflared.exe");
        Files.createDirectories(custom.getParent());
        Files.createFile(custom);

        assertEquals(
                Optional.of(custom.toAbsolutePath().normalize().toString()),
                CloudflareTunnelManager.resolveBinary(custom.toString(), tempDir, "", true));

        assertTrue(CloudflareTunnelManager.resolveBinary(
                tempDir.resolve("missing.exe").toString(), tempDir, "", true).isEmpty());
    }
}
