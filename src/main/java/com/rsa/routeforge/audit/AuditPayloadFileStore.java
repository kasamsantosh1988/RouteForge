package com.rsa.routeforge.audit;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.regex.Pattern;

/**
 * Writes audit payload bodies to disk instead of the database, organized by date so the
 * directory tree stays navigable and a retention job can delete whole day-folders at once.
 * <p>
 * Layout: {baseDir}/{category}/{yyyy}/{MM}/{dd}/{id}-{suffix}.json
 * e.g. /var/rsa-audit-payloads/route/2026/09/15/3f2a...-request.json
 */
@Component
public class AuditPayloadFileStore {

    /**
     * Every part of the path (partner code, category, id, suffix) must be one plain name: letters,
     * digits, '.', '_' or '-', not starting with '.', so it can never be "..", hold a separator or
     * leave the audit folder (VAPT 151573).
     */
    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}$");

    private final  Path baseDir;

    public AuditPayloadFileStore(@Value("${engine.audit.payload-dir}") String payloadDir) {
        this.baseDir = Path.of(payloadDir).toAbsolutePath().normalize();
    }

    /**
     * @return the file path written, or null if content was null (nothing to store).
     * @throws IOException on any filesystem failure — caller decides how to degrade.
     */
    public String store(String partnerCode,String category, String id, String suffix, String content) throws IOException {
        if (content == null) {
            return null;
        }
        requireSafe("partner code", partnerCode, true);
        requireSafe("category", category, false);
        requireSafe("id", id, false);
        requireSafe("suffix", suffix, false);
        Path  patnerBaseDir;
        if(StringUtils.isNotBlank(partnerCode))
            patnerBaseDir= baseDir.resolve(partnerCode);
        else
            patnerBaseDir=baseDir;

        String dateFolder=LocalDate.now().toString();
        Path dir = patnerBaseDir.resolve(dateFolder)
                .resolve(category);
        Files.createDirectories(dir);

        Path file = dir.resolve(id + "-" + suffix + ".json").normalize();
        // Second line of defence: whatever the parts were, the file must be inside the audit folder.
        if (!file.startsWith(baseDir)) {
            throw new IOException("Audit payload path escapes the audit folder; not written");
        }
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file.toString();
    }

    private static void requireSafe(String what, String value, boolean optional) throws IOException {
        if (optional && StringUtils.isBlank(value)) {
            return;
        }
        if (value == null || !SAFE_NAME.matcher(value).matches()) {
            // The value is not logged or echoed: it may be attacker-controlled.
            throw new IOException("Audit payload " + what + " is not a safe file name; not written");
        }
    }
}