import java.io.*;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 轻量级 JSON 日志压缩器
 * <p>
 * 功能：读取指定目录下所有 .log 文件，按日期分组压缩为 zip 归档。
 * 每个 zip 包含当天所有日志文件。
 * <p>
 * 日期提取策略：
 * 1. 优先从 JSON 内容中提取日期字段（timestamp / date / time / @timestamp 等）
 * 2. 回退到文件的最后修改时间
 * <p>
 * 边界处理：目录不存在、文件为空、编码异常、非 JSON 内容等。
 */
public class JsonLogCompressor {

    private static final int BUFFER_SIZE = 8192;
    private static final byte[] BOM_UTF8 = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    // 匹配常见 JSON 日期字段的正则（不依赖 JSON 库）
    private static final Pattern[] DATE_PATTERNS = {
            // "timestamp": "2026-06-10T12:34:56..."  或  "timestamp": "2026-06-10 12:34:56..."
            Pattern.compile("\"(?:@?timestamp|date|time|datetime|created_at|log_date)\"\\s*:\\s*\"(\\d{4}-\\d{2}-\\d{2})[T ]?"),
            // "timestamp": 1718000000000 (毫秒时间戳，13位)
            Pattern.compile("\"(?:@?timestamp|date|time|datetime|created_at|log_date)\"\\s*:\\s*(\\d{13})\\b"),
            // "timestamp": 1718000000 (秒时间戳，10位)
            Pattern.compile("\"(?:@?timestamp|date|time|datetime|created_at|log_date)\"\\s*:\\s*(\\d{10})\\b"),
    };

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final Path sourceDir;
    private final Path outputDir;
    private final boolean verbose;

    // 统计信息
    private int totalFiles = 0;
    private int processedFiles = 0;
    private int skippedFiles = 0;
    private int errorFiles = 0;

    public JsonLogCompressor(Path sourceDir, Path outputDir, boolean verbose) {
        this.sourceDir = sourceDir.normalize().toAbsolutePath();
        this.outputDir = outputDir.normalize().toAbsolutePath();
        this.verbose = verbose;
    }

    /**
     * 执行压缩主流程
     *
     * @return 生成的 zip 文件数量
     * @throws IOException 如果输出目录创建失败
     */
    public int compress() throws IOException {
        // 1. 校验源目录
        if (!Files.exists(sourceDir)) {
            System.err.println("[ERROR] 源目录不存在: " + sourceDir);
            return 0;
        }
        if (!Files.isDirectory(sourceDir)) {
            System.err.println("[ERROR] 指定路径不是目录: " + sourceDir);
            return 0;
        }

        // 2. 收集 .log 文件
        List<Path> logFiles = collectLogFiles(sourceDir);
        totalFiles = logFiles.size();

        if (logFiles.isEmpty()) {
            System.out.println("[INFO] 目录下没有找到 .log 文件: " + sourceDir);
            return 0;
        }

        System.out.println("[INFO] 找到 " + totalFiles + " 个 .log 文件");

        // 3. 按日期分组
        Map<String, List<Path>> dateGroups = groupByDate(logFiles);
        System.out.println("[INFO] 按日期分为 " + dateGroups.size() + " 组");

        // 4. 确保输出目录存在
        Files.createDirectories(outputDir);

        // 5. 为每个日期组创建 zip 归档
        int zipCount = 0;
        for (Map.Entry<String, List<Path>> entry : dateGroups.entrySet()) {
            String date = entry.getKey();
            List<Path> files = entry.getValue();
            Path zipPath = outputDir.resolve("logs_" + date + ".zip");

            try {
                createZipArchive(zipPath, files);
                zipCount++;
                System.out.println("[OK] " + zipPath.getFileName()
                        + " (" + files.size() + " 个文件)");
            } catch (IOException e) {
                System.err.println("[ERROR] 创建 zip 失败 [" + date + "]: " + e.getMessage());
            }
        }

        // 6. 打印统计
        printSummary();
        return zipCount;
    }

    /**
     * 收集目录下所有 .log 文件（非递归，仅当前层）
     */
    private List<Path> collectLogFiles(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".log"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .collect(Collectors.toList());
        }
    }

    /**
     * 按日期将文件分组
     */
    private Map<String, List<Path>> groupByDate(List<Path> logFiles) {
        // 使用 TreeMap 保持日期排序
        Map<String, List<Path>> groups = new TreeMap<>();

        for (Path file : logFiles) {
            String date = extractDate(file);
            groups.computeIfAbsent(date, k -> new ArrayList<>()).add(file);
        }
        return groups;
    }

    /**
     * 从文件中提取日期。
     * 策略：读取文件前 N 行，尝试从 JSON 中提取日期字段；失败则使用文件修改时间。
     */
    private String extractDate(Path file) {
        // 尝试从文件内容中提取日期（只读前 20 行，避免大文件性能问题）
        String dateFromContent = extractDateFromContent(file, 20);
        if (dateFromContent != null) {
            return dateFromContent;
        }

        // 回退到文件修改时间
        return extractDateFromFileAttribute(file);
    }

    /**
     * 从文件内容中提取日期
     */
    private String extractDateFromContent(Path file, int maxLines) {
        if (!Files.isReadable(file)) {
            logVerbose("  [WARN] 文件不可读，跳过内容解析: " + file.getFileName());
            return null;
        }

        try {
            // 检查文件是否为空
            long fileSize = Files.size(file);
            if (fileSize == 0) {
                logVerbose("  [WARN] 文件为空: " + file.getFileName());
                return null;
            }

            // 使用容错解码器处理编码异常
            List<String> lines = readLinesSafely(file, maxLines);

            for (String line : lines) {
                String trimmed = stripBom(line.trim());
                if (trimmed.isEmpty()) continue;

                String date = parseDateFromJsonLine(trimmed);
                if (date != null) {
                    return date;
                }
            }
        } catch (IOException e) {
            logVerbose("  [WARN] 读取文件失败: " + file.getFileName() + " - " + e.getMessage());
        }
        return null;
    }

    /**
     * 安全读取文件的前 N 行（处理编码异常）
     */
    private List<String> readLinesSafely(Path file, int maxLines) throws IOException {
        List<String> result = new ArrayList<>();
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), decoder))) {
            String line;
            int count = 0;
            while ((line = reader.readLine()) != null && count < maxLines) {
                result.add(line);
                count++;
            }
        }
        return result;
    }

    /**
     * 从单行 JSON 中解析日期
     */
    private String parseDateFromJsonLine(String line) {
        for (Pattern pattern : DATE_PATTERNS) {
            Matcher matcher = pattern.matcher(line);
            if (matcher.find()) {
                String value = matcher.group(1);
                String date = normalizeDateValue(value);
                if (date != null) {
                    return date;
                }
            }
        }
        return null;
    }

    /**
     * 将提取到的日期值标准化为 yyyy-MM-dd
     */
    private String normalizeDateValue(String value) {
        // 已经是 yyyy-MM-dd 格式（10个字符）
        if (value.matches("\\d{4}-\\d{2}-\\d{2}")) {
            try {
                LocalDate.parse(value, DATE_FMT);
                return value;
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }

        // 13位毫秒时间戳
        if (value.matches("\\d{13}")) {
            try {
                long millis = Long.parseLong(value);
                return LocalDateTime.ofInstant(
                        java.time.Instant.ofEpochMilli(millis),
                        ZoneId.systemDefault()
                ).format(DATE_FMT);
            } catch (Exception ignored) {
                return null;
            }
        }

        // 10位秒时间戳
        if (value.matches("\\d{10}")) {
            try {
                long seconds = Long.parseLong(value);
                return LocalDateTime.ofInstant(
                        java.time.Instant.ofEpochSecond(seconds),
                        ZoneId.systemDefault()
                ).format(DATE_FMT);
            } catch (Exception ignored) {
                return null;
            }
        }

        return null;
    }

    /**
     * 从文件属性中获取日期（回退方案）
     */
    private String extractDateFromFileAttribute(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            LocalDateTime ldt = LocalDateTime.ofInstant(
                    attrs.lastModifiedTime().toInstant(),
                    ZoneId.systemDefault()
            );
            return ldt.format(DATE_FMT);
        } catch (IOException e) {
            System.err.println("[ERROR] 无法读取文件属性: " + file.getFileName() + " - " + e.getMessage());
            errorFiles++;
            // 最终回退：使用今天的日期
            return LocalDate.now().format(DATE_FMT);
        }
    }

    /**
     * 创建 ZIP 归档
     */
    private void createZipArchive(Path zipPath, List<Path> files) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(Files.newOutputStream(zipPath)))) {

            byte[] buffer = new byte[BUFFER_SIZE];

            for (Path file : files) {
                addFileToZip(zos, file, buffer);
            }
        }
    }

    /**
     * 将单个文件添加到 ZIP 流中
     */
    private void addFileToZip(ZipOutputStream zos, Path file, byte[] buffer) throws IOException {
        String entryName = file.getFileName().toString();

        // 检查文件是否可读
        if (!Files.isReadable(file)) {
            System.err.println("[WARN] 跳过不可读文件: " + entryName);
            skippedFiles++;
            return;
        }

        // 检查空文件：仍然加入 zip，但记录警告
        long fileSize = Files.size(file);
        if (fileSize == 0) {
            logVerbose("  [WARN] 空文件已加入归档: " + entryName);
        }

        ZipEntry entry = new ZipEntry(entryName);
        entry.setTime(Files.getLastModifiedTime(file).toMillis());
        zos.putNextEntry(entry);

        // 使用容错读取处理编码异常
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        try (InputStream is = new BufferedInputStream(Files.newInputStream(file))) {
            int bytesRead;
            while ((bytesRead = is.read(buffer)) != -1) {
                zos.write(buffer, 0, bytesRead);
            }
        } catch (IOException e) {
            System.err.println("[WARN] 写入 zip 时出错 [" + entryName + "]: " + e.getMessage());
            errorFiles++;
        }

        zos.closeEntry();
        processedFiles++;
    }

    /**
     * 去除 UTF-8 BOM
     */
    private String stripBom(String line) {
        if (line.length() > 0 && line.charAt(0) == '\uFEFF') {
            return line.substring(1);
        }
        return line;
    }

    /**
     * 打印统计摘要
     */
    private void printSummary() {
        System.out.println();
        System.out.println("===== 压缩完成 =====");
        System.out.println("  总文件数:   " + totalFiles);
        System.out.println("  已处理:     " + processedFiles);
        System.out.println("  已跳过:     " + skippedFiles);
        System.out.println("  错误:       " + errorFiles);
        System.out.println("  输出目录:   " + outputDir);
        System.out.println("====================");
    }

    private void logVerbose(String message) {
        if (verbose) {
            System.out.println(message);
        }
    }

    // ======================== 入口 ========================

    public static void main(String[] args) {
        if (args.length < 1) {
            printUsage();
            System.exit(1);
        }

        Path sourceDir = Paths.get(args[0]);
        Path outputDir;
        boolean verbose = false;

        // 解析可选参数
        int i = 1;
        if (args.length > 1 && !args[1].startsWith("-")) {
            outputDir = Paths.get(args[1]);
            i = 2;
        } else {
            // 默认输出到源目录的上级目录下的 compressed_logs 文件夹
            outputDir = sourceDir.getParent() != null
                    ? sourceDir.getParent().resolve("compressed_logs")
                    : sourceDir.resolveSibling("compressed_logs");
        }

        for (; i < args.length; i++) {
            if ("-v".equals(args[i]) || "--verbose".equals(args[i])) {
                verbose = true;
            }
        }

        System.out.println("===== JSON 日志压缩器 =====");
        System.out.println("  源目录:   " + sourceDir.toAbsolutePath());
        System.out.println("  输出目录: " + outputDir.toAbsolutePath());
        System.out.println();

        JsonLogCompressor compressor = new JsonLogCompressor(sourceDir, outputDir, verbose);
        try {
            int zipCount = compressor.compress();
            if (zipCount > 0) {
                System.out.println("[INFO] 成功生成 " + zipCount + " 个 zip 归档");
            }
        } catch (IOException e) {
            System.err.println("[FATAL] 压缩过程发生严重错误: " + e.getMessage());
            System.exit(2);
        }
    }

    private static void printUsage() {
        System.out.println("用法: java JsonLogCompressor <源目录> [输出目录] [-v|--verbose]");
        System.out.println();
        System.out.println("参数:");
        System.out.println("  <源目录>     包含 .log 文件的目录（必填）");
        System.out.println("  [输出目录]   zip 文件输出目录（可选，默认为源目录同级的 compressed_logs）");
        System.out.println("  -v           显示详细日志");
        System.out.println();
        System.out.println("示例:");
        System.out.println("  java JsonLogCompressor /var/log/myapp");
        System.out.println("  java JsonLogCompressor /var/log/myapp /tmp/output -v");
    }
}
