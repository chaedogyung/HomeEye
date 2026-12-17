package com.homeEye.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HomeEye 웹 서버 구동 시 Cloudflare Tunnel(cloudflared)을 자동으로 시작하고,
 * 애플리케이션 종료 시 함께 정리하는 매니저입니다.
 * <ul>
 *     <li>{@code homeeye.tunnel.token}이 비어 있으면 Quick Tunnel(임시 {@code trycloudflare.com} 주소)을 실행합니다.</li>
 *     <li>{@code homeeye.tunnel.token}이 설정되어 있으면 Named Tunnel(고정 도메인)을 실행합니다.</li>
 *     <li>이미 실행 중인 {@code cloudflared} 프로세스가 있으면 중복 실행하지 않고 기존 프로세스를 유지합니다.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "homeeye.tunnel.auto-start", havingValue = "true")
public class CloudflareTunnelManager {

    private static final Logger log = LoggerFactory.getLogger(CloudflareTunnelManager.class);
    private static final Pattern QUICK_TUNNEL_URL_PATTERN =
            Pattern.compile("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com");

    private final String tunnelToken;
    private final String publicUrl;
    private final String configuredBinaryPath;

    private final Object lifecycleLock = new Object();
    private final AtomicReference<String> activeUrl = new AtomicReference<>();
    private Process tunnelProcess;
    private Thread shutdownHook;

    public CloudflareTunnelManager(
            @Value("${homeeye.tunnel.token:}") String tunnelToken,
            @Value("${homeeye.tunnel.public-url:}") String publicUrl,
            @Value("${homeeye.tunnel.binary-path:}") String configuredBinaryPath) {
        this.tunnelToken = trimToEmpty(tunnelToken);
        this.publicUrl = trimToEmpty(publicUrl);
        this.configuredBinaryPath = trimToEmpty(configuredBinaryPath);
    }

    /**
     * 실제 내장 웹 서버가 포트를 바인딩한 뒤 터널을 시작합니다.
     * (MOCK 환경의 {@code @SpringBootTest}에서는 호출되지 않습니다.)
     */
    @EventListener
    public void onWebServerInitialized(WebServerInitializedEvent event) {
        int port = event.getWebServer().getPort();
        startTunnel(port);
    }

    public void startTunnel(int localPort) {
        synchronized (lifecycleLock) {
            if (tunnelProcess != null && tunnelProcess.isAlive()) {
                return;
            }

            OptionalLong existingPid = findRunningCloudflaredPid();
            if (existingPid.isPresent()) {
                log.info("[HomeEye] 이미 실행 중인 cloudflared 프로세스(PID: {})가 감지되어 자동 실행을 건너뜁니다.",
                        existingPid.getAsLong());
                return;
            }

            Optional<String> binaryOpt = resolveBinary(
                    configuredBinaryPath,
                    Paths.get(System.getProperty("user.dir", ".")),
                    System.getenv("PATH"),
                    isWindows());
            if (binaryOpt.isEmpty()) {
                log.warn("[HomeEye] cloudflared 실행 파일을 찾을 수 없어 자동 터널을 시작하지 못했습니다. "
                        + "HomeEye/start-remote-access.ps1을 한 번 실행해 바이너리를 내려받거나 "
                        + "homeeye.tunnel.binary-path를 설정하세요.");
                return;
            }

            List<String> command = buildCommand(binaryOpt.get(), localPort);
            boolean namedTunnel = isNamedTunnel();

            try {
                ProcessBuilder builder = new ProcessBuilder(command);
                builder.redirectErrorStream(true);
                Process started = builder.start();
                this.tunnelProcess = started;

                if (shutdownHook == null) {
                    shutdownHook = new Thread(() -> stopTunnel(false), "cloudflare-tunnel-shutdown");
                    Runtime.getRuntime().addShutdownHook(shutdownHook);
                }

                if (namedTunnel) {
                    if (!publicUrl.isEmpty()) {
                        activeUrl.set(publicUrl);
                        logAccessBanner(publicUrl, "Named Tunnel (고정 주소)");
                    } else {
                        log.info("[HomeEye] Cloudflare Named Tunnel을 시작했습니다. (PID: {})", started.pid());
                    }
                } else {
                    log.info("[HomeEye] Cloudflare Quick Tunnel을 시작하는 중입니다... (target=http://localhost:{}, PID: {})",
                            localPort, started.pid());
                }

                Thread readerThread = new Thread(
                        () -> streamLogs(started, namedTunnel),
                        "cloudflare-tunnel-logger");
                readerThread.setDaemon(true);
                readerThread.start();
            } catch (IOException e) {
                log.warn("[HomeEye] Cloudflare Tunnel 실행에 실패했습니다: {}", e.getMessage());
            }
        }
    }

    @PreDestroy
    public void onDestroy() {
        stopTunnel(true);
    }

    public void stopTunnel(boolean removeShutdownHook) {
        synchronized (lifecycleLock) {
            Process proc = this.tunnelProcess;
            this.tunnelProcess = null;
            this.activeUrl.set(null);

            if (removeShutdownHook && shutdownHook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignored) {
                    // JVM이 이미 종료 중인 경우 무시
                }
                shutdownHook = null;
            }

            if (proc != null && proc.isAlive()) {
                long pid = proc.pid();
                log.info("[HomeEye] Cloudflare Tunnel 프로세스를 종료합니다. (PID: {})", pid);
                proc.destroy();
                try {
                    if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                        proc.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    proc.destroyForcibly();
                }
            }
        }
    }

    public Optional<String> getActiveUrl() {
        return Optional.ofNullable(activeUrl.get());
    }

    boolean isNamedTunnel() {
        return !tunnelToken.isEmpty();
    }

    List<String> buildCommand(String binary, int localPort) {
        List<String> command = new ArrayList<>();
        command.add(binary);
        command.add("tunnel");
        if (isNamedTunnel()) {
            command.add("run");
            command.add("--token");
            command.add(tunnelToken);
        } else {
            command.add("--url");
            command.add("http://localhost:" + localPort);
        }
        return command;
    }

    static Optional<String> extractQuickTunnelUrl(String line) {
        if (line == null || line.isEmpty()) {
            return Optional.empty();
        }
        Matcher matcher = QUICK_TUNNEL_URL_PATTERN.matcher(line);
        return matcher.find() ? Optional.of(matcher.group()) : Optional.empty();
    }

    static Optional<String> resolveBinary(String configuredPath, Path workingDir, String pathEnv, boolean windows) {
        String binaryName = windows ? "cloudflared.exe" : "cloudflared";

        if (configuredPath != null && !configuredPath.isBlank()) {
            Path custom = safePath(configuredPath.trim());
            if (custom != null && Files.isRegularFile(custom)) {
                return Optional.of(custom.toAbsolutePath().normalize().toString());
            }
            return Optional.empty();
        }

        if (workingDir != null) {
            Path directTools = workingDir.resolve(".tools").resolve(binaryName);
            if (Files.isRegularFile(directTools)) {
                return Optional.of(directTools.toAbsolutePath().normalize().toString());
            }
            Path nestedTools = workingDir.resolve("HomeEye").resolve(".tools").resolve(binaryName);
            if (Files.isRegularFile(nestedTools)) {
                return Optional.of(nestedTools.toAbsolutePath().normalize().toString());
            }
        }

        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String entry : pathEnv.split(Pattern.quote(File.pathSeparator))) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                Path candidate = safePath(entry.trim());
                if (candidate != null) {
                    Path resolved = candidate.resolve(binaryName);
                    if (Files.isRegularFile(resolved)) {
                        return Optional.of(resolved.toAbsolutePath().normalize().toString());
                    }
                }
            }
        }

        return Optional.empty();
    }

    private void streamLogs(Process process, boolean namedTunnel) {
        boolean bannerLogged = false;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!namedTunnel && !bannerLogged) {
                    Optional<String> urlOpt = extractQuickTunnelUrl(line);
                    if (urlOpt.isPresent()) {
                        String url = urlOpt.get();
                        activeUrl.set(url);
                        bannerLogged = true;
                        logAccessBanner(url, "Quick Tunnel (임시 주소)");
                        continue;
                    }
                }

                if (line.contains("Registered tunnel connection")) {
                    log.info("[cloudflared] {}", line);
                } else if (line.contains(" ERR ")) {
                    log.warn("[cloudflared] {}", line);
                } else {
                    log.debug("[cloudflared] {}", line);
                }
            }
        } catch (IOException e) {
            if (tunnelProcess == process) {
                log.debug("[cloudflared] 로그 스트림 종료: {}", e.getMessage());
            }
        }
    }

    private void logAccessBanner(String url, String modeLabel) {
        log.info("""
                
                ====================================================================
                  [HomeEye] Cloudflare {} 외부 접속 주소
                  {}
                  카메라 폰(Wi-Fi)과 뷰어 폰(LTE/5G) 모두 위 주소로 접속해
                  [같은 아이디]로 로그인하세요.
                ====================================================================
                """, modeLabel, url);
    }

    private OptionalLong findRunningCloudflaredPid() {
        return ProcessHandle.allProcesses()
                .filter(ProcessHandle::isAlive)
                .filter(ph -> ph.info().command()
                        .map(cmd -> {
                            String normalized = cmd.toLowerCase(Locale.ROOT);
                            return normalized.endsWith("\\cloudflared.exe")
                                    || normalized.endsWith("/cloudflared")
                                    || normalized.equals("cloudflared.exe")
                                    || normalized.equals("cloudflared");
                        })
                        .orElse(false))
                .mapToLong(ProcessHandle::pid)
                .findFirst();
    }

    private static Path safePath(String raw) {
        try {
            return Paths.get(raw);
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
