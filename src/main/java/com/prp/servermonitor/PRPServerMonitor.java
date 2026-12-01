
package com.prp.servermonitor;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.api.DedicatedServerModInitializer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

public final class PRPServerMonitor
        implements DedicatedServerModInitializer {

    private static final Logger LOGGER =
        LoggerFactory.getLogger("PRP Server Monitor");

    // Monitoring configuration
    private static final Path MONITOR_FOLDER =
        Path.of("prp-server-monitor");

    private static final Path WEBHOOK_FILE =
        MONITOR_FOLDER.resolve("webhook-url.txt");

    private static final int CHECK_INTERVAL = 5;

    // Discord configuration
    private static final String ALERT_ROLE_ID =
        "676191427105128481";

    private static final int ALERT_COLOR_RED = 15158332;
    private static final int ALERT_COLOR_GREEN = 5763719;

    private static final HttpClient HTTP_CLIENT =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Override
    public void onInitializeServer() {

        LOGGER.info("PRP Server Monitor initializing...");

        try {
            Files.createDirectories(MONITOR_FOLDER);

            // Create the initial approved permission baselines.
            createBaselineIfMissing("ops.json");
            createBaselineIfMissing("whitelist.json");

            Thread monitorThread = new Thread(
                PRPServerMonitor::monitorLoop,
                "PRP-Permission-Monitor"
            );

            monitorThread.setDaemon(true);
            monitorThread.start();

            LOGGER.info(
                "Monitoring ops.json and whitelist.json every {} seconds.",
                CHECK_INTERVAL
            );

        } catch (Exception e) {
            LOGGER.error(
                "Failed to initialize permission monitor.",
                e
            );
        }
    }

    private static void createBaselineIfMissing(
        String filename
    ) throws Exception {

        Path original = Path.of(filename);

        Path baseline = MONITOR_FOLDER.resolve(
            "baseline-" + filename
        );

        if (!Files.isRegularFile(original)) {
            throw new IllegalStateException(
                "Permission file missing: " + filename
            );
        }

        // Verify that the current file contains valid JSON.
        readEntries(
            original,
            filename.equals("ops.json")
        );

        if (Files.notExists(baseline)) {

            Files.copy(original, baseline);

            LOGGER.info(
                "Created permission baseline: {}",
                baseline
            );

        } else {

            readEntries(
                baseline,
                filename.equals("ops.json")
            );

            LOGGER.info(
                "Existing permission baseline loaded: {}",
                baseline
            );
        }
    }

    private static void monitorLoop() {

        Map<String, String> previousOps = null;
        Map<String, String> previousWhitelist = null;

        while (!Thread.currentThread().isInterrupted()) {

            try {

                Map<String, String> baselineOps =
                    readEntries(
                        MONITOR_FOLDER.resolve(
                            "baseline-ops.json"
                        ),
                        true
                    );

                Map<String, String> baselineWhitelist =
                    readEntries(
                        MONITOR_FOLDER.resolve(
                            "baseline-whitelist.json"
                        ),
                        false
                    );

                Map<String, String> currentOps =
                    readEntries(
                        Path.of("ops.json"),
                        true
                    );

                Map<String, String> currentWhitelist =
                    readEntries(
                        Path.of("whitelist.json"),
                        false
                    );

                List<String> changes = new ArrayList<>();

                // Detect operator permission changes.
                if (!currentOps.equals(previousOps)) {

                    if (!currentOps.equals(baselineOps)) {

                        changes.addAll(
                            compare(
                                "Operators",
                                baselineOps,
                                currentOps
                            )
                        );

                    } else if (
                        previousOps != null &&
                        !previousOps.equals(baselineOps)
                    ) {

                        changes.add(
                            "Operators RESTORED to baseline"
                        );
                    }
                }

                // Detect whitelist changes.
                if (!currentWhitelist.equals(
                    previousWhitelist
                )) {

                    if (!currentWhitelist.equals(
                        baselineWhitelist
                    )) {

                        changes.addAll(
                            compare(
                                "Whitelist",
                                baselineWhitelist,
                                currentWhitelist
                            )
                        );

                    } else if (
                        previousWhitelist != null &&
                        !previousWhitelist.equals(
                            baselineWhitelist
                        )
                    ) {

                        changes.add(
                            "Whitelist RESTORED to baseline"
                        );
                    }
                }

                // Report every detected change.
                for (String change : changes) {

                    LOGGER.warn(
                        "PERMISSION ALERT: {}",
                        change
                    );
                }

                if (!changes.isEmpty()) {
                    sendDiscordAlert(changes);
                }

                previousOps = currentOps;
                previousWhitelist = currentWhitelist;

            } catch (Exception e) {

                LOGGER.warn(
                    "Permission monitoring failed: {}",
                    e.toString()
                );
            }

            try {
                Thread.sleep(CHECK_INTERVAL * 1000L);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static Map<String, String> readEntries(
        Path file,
        boolean operatorFile
    ) throws Exception {

        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException(
                "Missing file: " + file
            );
        }

        JsonElement parsed = JsonParser.parseString(
            Files.readString(
                file,
                StandardCharsets.UTF_8
            )
        );

        if (!parsed.isJsonArray()) {
            throw new IllegalStateException(
                "Invalid JSON array: " + file
            );
        }

        Map<String, String> entries = new HashMap<>();

        for (JsonElement element : parsed.getAsJsonArray()) {

            if (!element.isJsonObject()) {
                continue;
            }

            JsonObject entry = element.getAsJsonObject();

            if (!entry.has("uuid") ||
                !entry.has("name")) {
                continue;
            }

            String uuid = entry.get("uuid")
                .getAsString()
                .toLowerCase(Locale.ROOT);

            String description = entry.get("name")
                .getAsString();

            if (operatorFile) {

                String level = entry.has("level")
                    ? entry.get("level").getAsString()
                    : "unknown";

                description += " (OP level " + level + ")";

                if (entry.has("bypassesPlayerLimit")) {
                    description +=
                        ", bypassesPlayerLimit=" +
                        entry.get("bypassesPlayerLimit")
                            .getAsString();
                }
            }

            entries.put(uuid, description);
        }

        return entries;
    }

    private static List<String> compare(
        String category,
        Map<String, String> baseline,
        Map<String, String> current
    ) {

        List<String> changes = new ArrayList<>();

        TreeSet<String> uuids = new TreeSet<>();

        uuids.addAll(baseline.keySet());
        uuids.addAll(current.keySet());

        for (String uuid : uuids) {

            String oldValue = baseline.get(uuid);
            String newValue = current.get(uuid);

            if (oldValue == null) {

                changes.add(
                    category + ": ADDED " +
                    newValue + " [" + uuid + "]"
                );

            } else if (newValue == null) {

                changes.add(
                    category + ": REMOVED " +
                    oldValue + " [" + uuid + "]"
                );

            } else if (!oldValue.equals(newValue)) {

                changes.add(
                    category + ": CHANGED " +
                    oldValue + " to " +
                    newValue + " [" + uuid + "]"
                );
            }
        }

        return changes;
    }

    private static void sendDiscordAlert(
        List<String> changes
    ) {

        if (!Files.isRegularFile(WEBHOOK_FILE)) {

            LOGGER.info(
                "Discord webhook not configured. Console alerts remain active."
            );

            return;
        }

        try {

            String webhookUrl = Files.readString(
                WEBHOOK_FILE,
                StandardCharsets.UTF_8
            ).trim();

            URI uri = URI.create(webhookUrl);

            // Only allow Discord webhook URLs.
            if (!"https".equalsIgnoreCase(
                    uri.getScheme()
                ) ||
                !"discord.com".equalsIgnoreCase(
                    uri.getHost()
                ) ||
                uri.getRawPath() == null ||
                !uri.getRawPath().matches(
                    "/api/webhooks/[0-9]+/[^/]+"
                ) ||
                uri.getRawQuery() != null ||
                uri.getRawFragment() != null) {

                LOGGER.warn("Invalid Discord webhook.");
                return;
            }

            // Ping the security role for new additions.
            boolean hasAddition = changes.stream()
                .anyMatch(change ->
                    change.contains(": ADDED ")
                );

            // Green only when every change is a restoration.
            boolean allRestored = changes.stream()
                .allMatch(change ->
                    change.contains("RESTORED to baseline")
                );

            int embedColor = allRestored
                ? ALERT_COLOR_GREEN
                : ALERT_COLOR_RED;

            String embedTitle = allRestored
                ? "PRP Server Monitor - Permissions Restored"
                : "PRP Server Monitor - Permission Change";

            StringBuilder description =
                new StringBuilder();

            for (String change : changes) {

                if (description.length() +
                    change.length() + 4 > 3800) {
                    break;
                }

                description.append("• ")
                    .append(change.replace("@", "＠"))
                    .append("\n");
            }

            JsonObject embed = new JsonObject();

            embed.addProperty(
                "title",
                embedTitle
            );

            embed.addProperty(
                "description",
                description.toString()
            );

            embed.addProperty(
                "color",
                embedColor
            );

            embed.addProperty(
                "timestamp",
                Instant.now().toString()
            );

            JsonArray embeds = new JsonArray();
            embeds.add(embed);

            JsonObject payload = new JsonObject();
            payload.add("embeds", embeds);

            JsonObject allowedMentions = new JsonObject();

            // Disable all automatic mentions by default.
            allowedMentions.add(
                "parse",
                new JsonArray()
            );

            if (hasAddition) {

                // Mention only our configured security role.
                payload.addProperty(
                    "content",
                    "<@&" + ALERT_ROLE_ID + ">"
                );

                JsonArray roles = new JsonArray();
                roles.add(ALERT_ROLE_ID);

                allowedMentions.add(
                    "roles",
                    roles
                );

            } else {

                // No role ping for removals or restoration.
                payload.addProperty(
                    "content",
                    ""
                );

                allowedMentions.add(
                    "roles",
                    new JsonArray()
                );
            }

            payload.add(
                "allowed_mentions",
                allowedMentions
            );

            HttpRequest request =
                HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header(
                        "Content-Type",
                        "application/json"
                    )
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            payload.toString(),
                            StandardCharsets.UTF_8
                        )
                    )
                    .build();

            HTTP_CLIENT.sendAsync(
                request,
                HttpResponse.BodyHandlers.discarding()
            ).whenComplete((response, error) -> {

                if (error != null) {

                    LOGGER.warn(
                        "Discord alert failed: {}",
                        error.toString()
                    );

                } else {

                    LOGGER.info(
                        "Discord HTTP status: {}",
                        response.statusCode()
                    );
                }
            });

        } catch (Exception e) {

            LOGGER.warn(
                "Failed to send Discord alert: {}",
                e.toString()
            );
        }
    }
}
