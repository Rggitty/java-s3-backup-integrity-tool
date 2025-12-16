import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

public class Main {

    // Usage:
    // java -cp out Main --bucket rithvik-s3-backups --dir "C:\path\to\folder" --prefix backups --dry-run
    // java -cp out Main --bucket rithvik-s3-backups --dir "C:\path\to\folder" --prefix backups

    public static void main(String[] args) throws Exception {
        Map<String, String> flags = parseArgs(args);

        String bucket = require(flags, "bucket");
        String dirStr = require(flags, "dir");
        String prefix = flags.getOrDefault("prefix", "backups");
        boolean dryRun = flags.containsKey("dry-run");

        Path dir = Paths.get(dirStr);
        if (!Files.exists(dir) || !Files.isDirectory(dir)) {
            System.err.println("ERROR: --dir must be an existing directory. Got: " + dir);
            System.exit(1);
        }

        List<Path> files = Files.walk(dir)
                .filter(Files::isRegularFile)
                .collect(Collectors.toList());

        if (files.isEmpty()) {
            System.out.println("No files found in directory: " + dir);
            return;
        }

        System.out.println("Bucket: " + bucket);
        System.out.println("Directory: " + dir.toAbsolutePath());
        System.out.println("Prefix: " + prefix);
        System.out.println("Mode: " + (dryRun ? "DRY RUN (no uploads)" : "UPLOAD"));
        System.out.println("Files found: " + files.size());
        System.out.println();

        List<ManifestEntry> manifest = new ArrayList<>();

        for (Path file : files) {
            String rel = dir.relativize(file).toString().replace("\\", "/");
            String s3Key = prefix + "/" + rel;

            long size = Files.size(file);
            String sha256 = sha256Hex(file);

            ManifestEntry entry = new ManifestEntry(rel, s3Key, size, sha256, "PENDING");
            manifest.add(entry);

            System.out.println((dryRun ? "[DRY] " : "[UP ] ") + rel + " -> s3://" + bucket + "/" + s3Key);

            if (!dryRun) {
                boolean ok = putObject(bucket, s3Key, file);
                entry.status = ok ? "UPLOADED" : "FAILED";
                if (!ok) {
                    System.err.println("  Upload failed for: " + file);
                }
            } else {
                entry.status = "DRY_RUN";
            }
        }

        // Write manifest.json next to where you ran the program
        String manifestName = "manifest-" + Instant.now().toString().replace(":", "-") + ".json";
        Path manifestPath = Paths.get(manifestName);
        writeManifest(manifestPath, bucket, prefix, dir, manifest);

        System.out.println("\nWrote manifest: " + manifestPath.toAbsolutePath());
        System.out.println("Done.");
    }

    private static boolean putObject(String bucket, String key, Path file) throws IOException, InterruptedException {
        // Uses AWS CLI:
        // aws s3api put-object --bucket BUCKET --key KEY --body FILEPATH
        List<String> cmd = List.of(
                "aws", "s3api", "put-object",
                "--bucket", bucket,
                "--key", key,
                "--body", file.toAbsolutePath().toString()
        );

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();

        String out = readAll(p.getInputStream());
        int code = p.waitFor();

        if (code != 0) {
            System.err.println("aws cli error (" + code + "): " + out);
            return false;
        }
        return true;
    }

    private static String sha256Hex(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) {
                digest.update(buf, 0, r);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void writeManifest(Path out, String bucket, String prefix, Path dir, List<ManifestEntry> entries) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"bucket\": ").append(json(bucket)).append(",\n");
        sb.append("  \"prefix\": ").append(json(prefix)).append(",\n");
        sb.append("  \"sourceDirectory\": ").append(json(dir.toAbsolutePath().toString())).append(",\n");
        sb.append("  \"generatedAt\": ").append(json(Instant.now().toString())).append(",\n");
        sb.append("  \"files\": [\n");
        for (int i = 0; i < entries.size(); i++) {
            ManifestEntry e = entries.get(i);
            sb.append("    {\n");
            sb.append("      \"relativePath\": ").append(json(e.relativePath)).append(",\n");
            sb.append("      \"s3Key\": ").append(json(e.s3Key)).append(",\n");
            sb.append("      \"sizeBytes\": ").append(e.sizeBytes).append(",\n");
            sb.append("      \"sha256\": ").append(json(e.sha256)).append(",\n");
            sb.append("      \"status\": ").append(json(e.status)).append("\n");
            sb.append("    }").append(i == entries.size() - 1 ? "\n" : ",\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        Files.writeString(out, sb.toString());
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        in.transferTo(baos);
        return baos.toString();
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--dry-run")) {
                m.put("dry-run", "true");
            } else if (a.startsWith("--")) {
                String key = a.substring(2);
                if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for " + a);
                m.put(key, args[++i]);
            }
        }
        return m;
    }

    private static String require(Map<String, String> m, String key) {
        String v = m.get(key);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Missing required flag: --" + key);
        return v;
    }

    static class ManifestEntry {
        String relativePath;
        String s3Key;
        long sizeBytes;
        String sha256;
        String status;

        ManifestEntry(String relativePath, String s3Key, long sizeBytes, String sha256, String status) {
            this.relativePath = relativePath;
            this.s3Key = s3Key;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
            this.status = status;
        }
    }
}
