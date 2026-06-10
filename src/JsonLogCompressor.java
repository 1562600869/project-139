import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 轻量级JSON日志压缩器
 * 读取指定目录下所有.log文件，按日期分组压缩为zip归档。
 * 无第三方依赖，仅使用JDK标准库。
 */
public class JsonLogCompressor {

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final String ZIP_PREFIX = "logs_";

    /**
     * 按文件最后修改日期对.log文件进行分组
     */
    private static Map<LocalDate, List<Path>> groupLogFilesByDate(Path dir) throws IOException {
        Map<LocalDate, List<Path>> grouped = new TreeMap<>();

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.log")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }

                Instant lastModified = Files.getLastModifiedTime(file).toInstant();
                LocalDate date = lastModified.atZone(ZoneId.systemDefault()).toLocalDate();

                grouped.computeIfAbsent(date, k -> new ArrayList<>()).add(file);
            }
        }

        return grouped;
    }

    /**
     * 安全读取文件内容，处理编码异常。
     * 先尝试UTF-8严格解码，若失败则使用ISO-8859-1兜底（无损读取原始字节）。
     */
    private static byte[] safeReadFile(Path file) throws IOException {
        byte[] rawBytes = Files.readAllBytes(file);

        // 空文件直接返回
        if (rawBytes.length == 0) {
            System.out.println("  [警告] 文件为空，跳过内容: " + file.getFileName());
            return rawBytes;
        }

        // 验证是否为合法UTF-8
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(java.nio.ByteBuffer.wrap(rawBytes));
        } catch (CharacterCodingException e) {
            System.out.println("  [警告] 文件编码非UTF-8，使用ISO-8859-1读取: " + file.getFileName());
            // 原始字节保持不变，仅记录警告
        }

        return rawBytes;
    }

    /**
     * 将一组日志文件压缩为zip归档
     */
    private static Path compressToZip(LocalDate date, List<Path> logFiles, Path outputDir) throws IOException {
        String zipName = ZIP_PREFIX + date.format(DATE_FORMAT) + ".zip";
        Path zipPath = outputDir.resolve(zipName);

        // 若zip已存在，添加序号避免覆盖
        int seq = 1;
        while (Files.exists(zipPath)) {
            zipName = ZIP_PREFIX + date.format(DATE_FORMAT) + "_" + seq + ".zip";
            zipPath = outputDir.resolve(zipName);
            seq++;
        }

        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(Files.newOutputStream(zipPath)), StandardCharsets.UTF_8)) {

            Set<String> entryNames = new HashSet<>();

            for (Path logFile : logFiles) {
                String entryName = logFile.getFileName().toString();

                // 处理同名文件
                if (!entryNames.add(entryName)) {
                    String baseName = entryName.substring(0, entryName.lastIndexOf('.'));
                    String ext = entryName.substring(entryName.lastIndexOf('.'));
                    int dupSeq = 1;
                    do {
                        entryName = baseName + "_" + dupSeq + ext;
                        dupSeq++;
                    } while (!entryNames.add(entryName));
                }

                try {
                    byte[] content = safeReadFile(logFile);

                    ZipEntry entry = new ZipEntry(entryName);
                    entry.setTime(Files.getLastModifiedTime(logFile).toMillis());
                    zos.putNextEntry(entry);

                    if (content.length > 0) {
                        zos.write(content);
                    }

                    zos.closeEntry();
                    System.out.println("  已添加: " + logFile.getFileName()
                            + " (" + formatSize(content.length) + ")");
                } catch (IOException e) {
                    System.err.println("  [错误] 无法读取文件 " + logFile.getFileName() + ": " + e.getMessage());
                }
            }
        }

        return zipPath;
    }

    /**
     * 格式化文件大小
     */
    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / (1024.0 * 1024));
    }

    /**
     * 执行压缩任务
     *
     * @param inputDir  输入目录（包含.log文件）
     * @param outputDir 输出目录（存放zip归档），null表示与输入目录相同
     */
    public static void compress(String inputDir, String outputDir) {
        Path inPath = Paths.get(inputDir);
        Path outPath = (outputDir != null) ? Paths.get(outputDir) : inPath;

        // 边界检查：输入目录是否存在
        if (!Files.exists(inPath)) {
            System.err.println("[错误] 输入目录不存在: " + inPath.toAbsolutePath());
            return;
        }
        if (!Files.isDirectory(inPath)) {
            System.err.println("[错误] 路径不是目录: " + inPath.toAbsolutePath());
            return;
        }

        // 创建输出目录（如果不存在）
        try {
            Files.createDirectories(outPath);
        } catch (IOException e) {
            System.err.println("[错误] 无法创建输出目录: " + e.getMessage());
            return;
        }

        System.out.println("JSON日志压缩器");
        System.out.println("输入目录: " + inPath.toAbsolutePath());
        System.out.println("输出目录: " + outPath.toAbsolutePath());
        System.out.println("========================================");

        // 按日期分组
        Map<LocalDate, List<Path>> grouped;
        try {
            grouped = groupLogFilesByDate(inPath);
        } catch (IOException e) {
            System.err.println("[错误] 读取目录失败: " + e.getMessage());
            return;
        }

        if (grouped.isEmpty()) {
            System.out.println("[提示] 目录中没有找到.log文件");
            return;
        }

        // 统计信息
        int totalFiles = grouped.values().stream().mapToInt(List::size).sum();
        System.out.println("找到 " + totalFiles + " 个日志文件，分布在 " + grouped.size() + " 个日期\n");

        int successCount = 0;
        long totalZipSize = 0;

        // 按日期逐组压缩
        for (Map.Entry<LocalDate, List<Path>> entry : grouped.entrySet()) {
            LocalDate date = entry.getKey();
            List<Path> files = entry.getValue();

            System.out.println("[" + date.format(DATE_FORMAT) + "] " + files.size() + " 个文件:");

            try {
                Path zipFile = compressToZip(date, files, outPath);
                long zipSize = Files.size(zipFile);
                totalZipSize += zipSize;
                successCount++;
                System.out.println("  -> 已生成: " + zipFile.getFileName()
                        + " (" + formatSize(zipSize) + ")\n");
            } catch (IOException e) {
                System.err.println("  [错误] 压缩失败: " + e.getMessage() + "\n");
            }
        }

        // 最终汇总
        System.out.println("========================================");
        System.out.println("完成! 生成 " + successCount + " 个zip归档，总大小: " + formatSize(totalZipSize));
    }

    public static void main(String[] args) {
        if (args.length < 1) {
            System.out.println("用法: java JsonLogCompressor <日志目录> [输出目录]");
            System.out.println("  <日志目录>  包含.log文件的目录路径");
            System.out.println("  [输出目录]  zip归档输出路径（可选，默认与日志目录相同）");
            System.out.println();
            System.out.println("示例:");
            System.out.println("  java JsonLogCompressor /var/log/app");
            System.out.println("  java JsonLogCompressor /var/log/app /tmp/archives");
            return;
        }

        String inputDir = args[0];
        String outputDir = (args.length >= 2) ? args[1] : null;

        compress(inputDir, outputDir);
    }
}
