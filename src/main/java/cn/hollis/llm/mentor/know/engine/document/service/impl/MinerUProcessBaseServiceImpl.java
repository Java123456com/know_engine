package cn.hollis.llm.mentor.know.engine.document.service.impl;

import cn.hollis.llm.mentor.know.engine.document.constant.ContentType;
import cn.hollis.llm.mentor.know.engine.document.constant.DocumentStatus;
import cn.hollis.llm.mentor.know.engine.document.entity.KnowledgeDocument;
import cn.hollis.llm.mentor.know.engine.document.service.FileProcessService;
import cn.hollis.llm.mentor.know.engine.document.service.FileStorageService;
import cn.hollis.llm.mentor.know.engine.document.service.KnowledgeDocumentService;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.openai.OpenAiChatModel;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.entity.mime.MultipartEntityBuilder;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.Assert;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static cn.hollis.llm.mentor.know.engine.document.constant.ContentType.ZIP;

/**
 * 文件处理服务 - 负责文档转换处理
 */
@Slf4j
public abstract class MinerUProcessBaseServiceImpl implements FileProcessService {

    private static final String CONVERTED_FILE_DIR = "converted/";

    @Autowired
    private FileStorageService fileStorageService;

    @Autowired
    private KnowledgeDocumentService knowledgeDocumentService;

    @Value("${file.parse.api.url:https://mineru.net/api/v4}")
    private String fileParseApiUrl;

    @Value("${file.parse.api.api-key:}")
    private String fileParseApiKey;

    @Value("${file.parse.api.model-version:vlm}")
    private String minerUModelVersion;

    @Value("${file.parse.api.language:ch}")
    private String minerULanguage;

    @Value("${file.parse.api.is-ocr:false}")
    private boolean minerUOcr;

    @Value("${file.parse.api.enable-formula:true}")
    private boolean minerUEnableFormula;

    @Value("${file.parse.api.enable-table:true}")
    private boolean minerUEnableTable;

    @Value("${file.parse.api.connectTimeout:30000}")
    private int connectTimeout;

    @Value("${file.parse.api.responseTimeout:300000}")
    private int responseTimeout;

    @Value("${file.parse.api.poll-interval-ms:5000}")
    private long pollIntervalMs;

    @Value("${file.parse.api.max-poll-times:120}")
    private int maxPollTimes;

    /**
     * 处理文档转换 - Markdown 格式
     * 1. 从 MinIO 下载文件
     * 2. 调用文档解析接口获取md/zip
     * 3. 转换后的文档保存在minio上
     * 3. 更新文档状态和转换后的 URL
     *
     * @param document 文档对象
     */
    public String processDocument(KnowledgeDocument document, InputStream inputStream) {
        return processDocumentToMarkdownFromZip(document, inputStream);
    }

    /**
     * 处理文档转换为 Markdown 格式
     *
     * @param document 文档对象
     */
    public String processDocumentToMarkdown(KnowledgeDocument document, InputStream inputStream) {
        log.info("开始处理文档转换为 Markdown，documentId: {}", document.getDocTitle());

        // 更新状态为转换中
        knowledgeDocumentService.advanceDocumentAndVersionStatus(document.getDocId(), document.getCurrentVersionId(), DocumentStatus.CONVERTING);

        try {
            // 生成一串数字，避免文件名的中文乱码
            String docTitle = buildApiFileName(document.getDocTitle());

            // 调用文档解析获取 Markdown
            String parseResult = parseDocumentToMarkdown(docTitle, inputStream);

            String markdownContent = JSON.parseObject(parseResult).getJSONObject("results").getJSONObject(docTitle).getString("md_content");
            // 保存转换后的内容到 MinIO
            String convertedObjectName = CONVERTED_FILE_DIR + document.getDocTitle().substring(0, document.getDocTitle().lastIndexOf(".")) + ".md";
            String convertedUrl = fileStorageService.uploadFile(convertedObjectName, markdownContent.getBytes(), ContentType.TEXT_MARKDOWN);

            // 更新文档状态为已转换
            knowledgeDocumentService.advanceDocumentAndVersionStatus(document.getDocId(), document.getCurrentVersionId(), DocumentStatus.CONVERTED);
            log.info("文档 Markdown 转换完成，documentId: {}", document.getDocTitle());
            return convertedUrl;
        } catch (Exception e) {
            log.error("文档 Markdown 转换失败，documentId: {}", document.getDocTitle(), e);
            // 转换失败，状态回滚为 UPLOADED
            document.setStatus(DocumentStatus.UPLOADED);
            boolean result = knowledgeDocumentService.updateById(document);
            Assert.isTrue(result, "文件UPLOADED状态更新失败");
            throw new RuntimeException("文档 Markdown 转换失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(inputStream);
        }
    }


    /**
     * 处理文档转换为 ZIP 格式
     * 1. 从 MinIO 下载文件
     * 2. 调用文档解析接口获取 ZIP（包含 Markdown 和图片）
     * 3. 更新文档状态和转换后的 URL
     *
     * @param document 文档对象
     */
    public String processDocumentToZip(KnowledgeDocument document, InputStream inputStream) {
        log.info("开始处理文档转换为 ZIP，documentId: {}", document.getDocTitle());

        // 更新状态为转换中
        knowledgeDocumentService.advanceDocumentAndVersionStatus(document.getDocId(), document.getCurrentVersionId(), DocumentStatus.CONVERTING);

        try {
            // 生成一串数字，避免文件名的中文乱码
            String docTitle = buildApiFileName(document.getDocTitle());

            // 调用文档解析获取 ZIP 格式响应
            byte[] zipBytes = parseDocumentToZip(docTitle, inputStream);

            // 保存转换后的 ZIP 到 MinIO
            String convertedObjectName = CONVERTED_FILE_DIR + document.getDocTitle().substring(0, document.getDocTitle().lastIndexOf(".")) + ".zip";
            String convertedUrl = fileStorageService.uploadFile(convertedObjectName, zipBytes, ZIP);

            // 更新文档状态为已转换
            knowledgeDocumentService.advanceDocumentAndVersionStatus(document.getDocId(), document.getCurrentVersionId(), DocumentStatus.CONVERTED);

            log.info("文档 ZIP 转换完成，documentId: {}", document.getDocTitle());
            return convertedUrl;
        } catch (Exception e) {
            log.error("文档 ZIP 转换失败，documentId: {}", document.getDocTitle(), e);
            // 转换失败，状态回滚为 UPLOADED
            document.setStatus(DocumentStatus.UPLOADED);
            boolean result = knowledgeDocumentService.updateById(document);
            Assert.isTrue(result, "文件UPLOADED状态更新失败");
            throw new RuntimeException("文档 ZIP 转换失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(inputStream);
        }
    }

    /**
     * 处理文档转换为 ZIP 格式
     * 1. 调用文档解析接口获取 ZIP（包含 Markdown 和图片）
     * 2. 保存 ZIP 到本地磁盘
     * 3. 解压 ZIP 文件
     * 4. 上传解压后的 md 和图片到 MinIO
     * 5. 替换 md 中的图片地址为 MinIO 地址
     * 6. 调用 LLM 生成图片描述并更新 md
     * 7. 保存 md 的 MinIO 地址到 convertedUrl
     * 8. 异步清理本地临时文件
     *
     * @param document 文档对象
     */
    public String processDocumentToMarkdownFromZip(KnowledgeDocument document, InputStream inputStream) {
        log.info("开始处理文档转换为 ZIP，documentId: {}", document.getDocTitle());

        // 更新状态为转换中
        knowledgeDocumentService.advanceDocumentAndVersionStatus(document.getDocId(), document.getCurrentVersionId(), DocumentStatus.CONVERTING);

        String zipFilePath = null;
        String extractDir = null;

        try {
            // 生成一串数字，避免文件名的中文乱码
            String docTitle = buildApiFileName(document.getDocTitle());

            // 1. 调用文档解析获取 ZIP 格式响应
            byte[] zipBytes = parseDocumentToZip(docTitle, inputStream);

            // 2. 保存 ZIP 到本地临时目录
            String tempDir = System.getProperty("java.io.tmpdir");
            String uniqueId = UUID.randomUUID().toString();
            zipFilePath = tempDir + File.separator + uniqueId + ".zip";
            extractDir = tempDir + File.separator + uniqueId + "_extracted";

            Files.write(Paths.get(zipFilePath), zipBytes);
            log.info("ZIP 文件已保存到本地: {}", zipFilePath);

            // 3. 解压 ZIP 文件
            extractZip(zipFilePath, extractDir);
            log.info("ZIP 文件已解压到: {}", extractDir);

            // 4. 上传解压后的 md 和图片到 MinIO，并处理 md 内容
            String mdMinioUrl = processExtractedFiles(document, extractDir);

            // 5. 更新文档状态为已转换
            knowledgeDocumentService.advanceDocumentAndVersionStatus(document.getDocId(), document.getCurrentVersionId(), DocumentStatus.CONVERTED);

            log.info("文档 ZIP 转换完成，documentId: {}, mdUrl: {}", document.getDocTitle(), mdMinioUrl);
            return mdMinioUrl;
        } catch (Exception e) {
            log.error("文档 ZIP 转换失败，documentId: {}", document.getDocTitle(), e);
            // 转换失败，状态回滚为 UPLOADED
            document.setStatus(DocumentStatus.UPLOADED);
            boolean result = knowledgeDocumentService.updateById(document);
            Assert.isTrue(result, "文件UPLOADED状态更新失败");
            throw new RuntimeException("文档 ZIP 转换失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(inputStream);
            // 异步清理临时文件
            cleanupTempFilesAsync(zipFilePath, extractDir);
        }
    }

    /**
     * 解压 ZIP 文件到指定目录
     */
    private void extractZip(String zipFilePath, String extractDir) throws IOException {
        Path extractPath = Paths.get(extractDir);
        Files.createDirectories(extractPath);

        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFilePath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path entryPath = extractPath.resolve(entry.getName());

                // 安全检查：防止 ZIP 路径遍历攻击
                if (!entryPath.normalize().startsWith(extractPath.normalize())) {
                    log.warn("跳过不安全的 ZIP 条目: {}", entry.getName());
                    continue;
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    Files.createDirectories(entryPath.getParent());
                    Files.copy(zis, entryPath, StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
            }
        }
    }

    /**
     * 处理解压后的文件：上传 md 和图片到 MinIO，替换图片地址，生成图片描述
     */
    private String processExtractedFiles(KnowledgeDocument document, String extractDir) throws Exception {
        Path extractPath = Paths.get(extractDir);

        // 查找所有的 md 文件和图片文件
        Path mdFile = null;
        java.util.List<Path> imageFiles = new java.util.ArrayList<>();

        try (Stream<Path> paths = Files.walk(extractPath)) {
            for (Path path : paths.toList()) {
                if (Files.isRegularFile(path)) {
                    String fileName = path.getFileName().toString().toLowerCase();
                    if (fileName.endsWith(".md")) {
                        mdFile = path;
                    } else if (fileName.endsWith(".png") || fileName.endsWith(".jpg") ||
                            fileName.endsWith(".jpeg") || fileName.endsWith(".gif") ||
                            fileName.endsWith(".webp") || fileName.endsWith(".bmp")) {
                        imageFiles.add(path);
                    }
                }
            }
        }

        if (mdFile == null) {
            throw new RuntimeException("解压后的文件夹中未找到 Markdown 文件");
        }

        log.info("找到 Markdown 文件: {}, 图片文件数量: {}", mdFile, imageFiles.size());

        // 上传图片到 MinIO，并建立本地文件名到 MinIO URL 的映射
        java.util.Map<String, String> imageUrlMap = new java.util.HashMap<>();
        String baseObjectName = CONVERTED_FILE_DIR + document.getDocTitle() + "/";

        for (Path imagePath : imageFiles) {
            String imageName = imagePath.getFileName().toString();
            byte[] imageBytes = Files.readAllBytes(imagePath);
            String contentType = getImageContentType(imageName);
            String objectName = baseObjectName + "images/" + imageName;
            String imageUrl = fileStorageService.uploadFile(objectName, imageBytes, contentType);
            imageUrlMap.put(imageName, imageUrl);
            log.info("图片已上传到 MinIO: {} -> {}", imageName, imageUrl);
        }

        // 读取 md 文件内容
        String mdContent = Files.readString(mdFile, StandardCharsets.UTF_8);

        // 替换 md 中的图片地址为 MinIO 地址，并生成图片描述
        String processedMdContent = processMarkdownImages(mdContent, imageUrlMap);

        // 上传处理后的 md 文件到 MinIO
        String mdObjectName = baseObjectName + mdFile.getFileName().toString();
        String mdUrl = fileStorageService.uploadFile(mdObjectName, processedMdContent.getBytes(StandardCharsets.UTF_8), ContentType.TEXT_MARKDOWN);
        log.info("Markdown 文件已上传到 MinIO: {}", mdUrl);

        return mdUrl;
    }

    /**
     * 获取图片的 Content-Type
     */
    private String getImageContentType(String fileName) {
        String lowerName = fileName.toLowerCase();
        if (lowerName.endsWith(".png")) return "image/png";
        if (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) return "image/jpeg";
        if (lowerName.endsWith(".gif")) return "image/gif";
        if (lowerName.endsWith(".webp")) return "image/webp";
        if (lowerName.endsWith(".bmp")) return "image/bmp";
        return "application/octet-stream";
    }

    /**
     * 处理 Markdown 中的图片标签：替换地址并生成图片描述
     * 匹配格式: ![](xxx.png) 或 ![alt](xxx.png)
     */
    private String processMarkdownImages(String mdContent, java.util.Map<String, String> imageUrlMap) {
        // 匹配图片标签的正则表达式: ![alt](path)
        Pattern pattern = Pattern.compile("!\\[(.*?)\\]\\(([^)]+)\\)");
        Matcher matcher = pattern.matcher(mdContent);

        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String altText = matcher.group(1);
            String imagePath = matcher.group(2);

            // 提取图片文件名
            String imageName = Paths.get(imagePath).getFileName().toString();

            // 获取 MinIO 上的图片 URL
            String minioUrl = imageUrlMap.get(imageName);
            if (minioUrl == null) {
                // 如果找不到对应的 MinIO URL，保持原样
                log.warn("未找到图片 {} 对应的 MinIO URL", imageName);
                matcher.appendReplacement(result, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }

            // 生成图片描述（mock 实现）
            String imageDescription = generateImageDescription(minioUrl);

            // 构建新的图片标签: ![描述](minio_url)
            String newImageTag = "![" + imageDescription + "](" + minioUrl + ")";
            matcher.appendReplacement(result, Matcher.quoteReplacement(newImageTag));

            log.info("图片标签已处理: {} -> {}", imagePath, minioUrl);
        }
        matcher.appendTail(result);

        return result.toString();
    }

    @Value("${langchain4j.open-ai.chat-model.api-key}")
    private String chatModelApiKey;

    @Value("${langchain4j.open-ai.chat-model.base-url}")
    private String chatModelBaseUrl;

    /**
     * 生成图片描述
     * 需要注意的是，如果你用的是外部的模型，这个url需要是公网可以访问的url。否则模型需要能和MinIO进行内网通信。
     */
    public String generateImageDescription(String imageUrl) {
        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .apiKey(chatModelApiKey)
                .baseUrl(chatModelBaseUrl)
                .modelName("qwen3-vl-plus")
                .temperature(0.7)
                .logResponses(true)
                .logRequests(true)
                .build();

        UserMessage userMessage = UserMessage.from(new TextContent("请描述这张图片的内容，包括场景、对象、布局、颜色、文字信息，直接输出纯文本描述，不要多余说明，不要增加任何特殊符号，特别是换行符"), new ImageContent(imageUrl));
        return chatModel.chat(userMessage).aiMessage().text();
    }

    /**
     * 异步清理临时文件
     */
    private void cleanupTempFilesAsync(String zipFilePath, String extractDir) {
        if (zipFilePath == null && extractDir == null) {
            return;
        }

        Thread.startVirtualThread(() -> {
            try {
                // 删除 ZIP 文件
                if (zipFilePath != null) {
                    Files.deleteIfExists(Paths.get(zipFilePath));
                    log.info("临时 ZIP 文件已删除: {}", zipFilePath);
                }

                // 删除解压目录
                if (extractDir != null) {
                    deleteDirectory(Paths.get(extractDir));
                    log.info("临时解压目录已删除: {}", extractDir);
                }
            } catch (Exception e) {
                log.warn("清理临时文件失败", e);
            }
        });
    }

    /**
     * 递归删除目录
     */
    private void deleteDirectory(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }

        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted((a, b) -> -a.compareTo(b)) // 反向排序，先删除子文件/目录
                    .forEach(path -> {
                        try {
                            Files.delete(path);
                        } catch (IOException e) {
                            log.warn("删除文件失败: {}", path, e);
                        }
                    });
        }
    }

    /**
     * 调用文件解析接口
     * 使用 Apache HttpClient 5 替代 HttpURLConnection，提供更好的超时控制和连接管理
     *
     * @param fileName   文件名
     * @param fileStream 文件输入流
     * @return 解析结果
     */
    private String parseDocumentToMarkdown(String fileName, InputStream fileStream) {
        if (isMinerUOfficialApi()) {
            try {
                byte[] zipBytes = parseDocumentToZip(fileName, fileStream);
                String markdownContent = extractMarkdownFromZip(zipBytes);
                JSONObject fileResult = new JSONObject();
                fileResult.put("md_content", markdownContent);
                JSONObject results = new JSONObject();
                results.put(fileName, fileResult);
                JSONObject response = new JSONObject();
                response.put("results", results);
                return response.toJSONString();
            } catch (Exception e) {
                log.error("调用 MinerU 官方 API 转换 Markdown 失败", e);
                throw new RuntimeException("调用 MinerU 官方 API 转换 Markdown 失败: " + e.getMessage(), e);
            }
        }

        String url = fileParseApiUrl + "/file_parse";

        // 配置请求超时
        RequestConfig requestConfig = RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofMilliseconds(connectTimeout)).setResponseTimeout(Timeout.ofMilliseconds(responseTimeout)).build();

        try (CloseableHttpClient httpClient = HttpClients.custom().setDefaultRequestConfig(requestConfig).build()) {

            HttpPost httpPost = new HttpPost(url);
            httpPost.setHeader("Accept", "application/json");

            // 构建 multipart 请求体
            HttpEntity multipartEntity = MultipartEntityBuilder.create().addBinaryBody("files", fileStream, org.apache.hc.core5.http.ContentType.APPLICATION_OCTET_STREAM, fileName).addTextBody("backend", "pipeline").addTextBody("response_format_zip", "false").addTextBody("return_images", "false").addTextBody("return_model_output", "false").addTextBody("return_middle_json", "false").build();

            httpPost.setEntity(multipartEntity);

            log.info("开始调用文件解析接口: {}", url);

            try (CloseableHttpResponse response = httpClient.execute(httpPost)) {
                int statusCode = response.getCode();
                log.info("文件解析接口响应状态码: {}", statusCode);

                HttpEntity responseEntity = response.getEntity();
                String responseBody = responseEntity != null ? EntityUtils.toString(responseEntity, "UTF-8") : "";

                if (statusCode == 200) {
                    log.info("文件解析接口调用成功，响应体长度: {}", responseBody.length());
                    return responseBody;
                } else {
                    log.error("文件解析接口调用失败，状态码: {}, 响应: {}", statusCode, responseBody);
                    throw new RuntimeException("文件解析接口调用失败: HTTP " + statusCode + ", " + responseBody);
                }
            }
        } catch (Exception e) {
            log.error("调用文件解析接口异常", e);
            throw new RuntimeException("调用文件解析接口失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(fileStream);
        }
    }

    /**
     * 调用文件解析接口，获取 ZIP 格式响应
     * 使用 Apache HttpClient 5，支持流式下载大文件
     *
     * @param fileName   文件名
     * @param fileStream 文件输入流
     * @return ZIP 文件字节数组
     */
    private byte[] parseDocumentToZip(String fileName, InputStream fileStream) {
        if (isMinerUOfficialApi()) {
            if (fileParseApiKey == null || fileParseApiKey.isBlank()) {
                throw new RuntimeException("MinerU API Key 未配置，请在 file.parse.api.api-key 中填写官方 API Key");
            }

            RequestConfig requestConfig = RequestConfig.custom()
                    .setConnectionRequestTimeout(Timeout.ofMilliseconds(connectTimeout))
                    .setResponseTimeout(Timeout.ofMilliseconds(responseTimeout))
                    .build();

            try (CloseableHttpClient httpClient = HttpClients.custom().setDefaultRequestConfig(requestConfig).build()) {
                byte[] fileBytes = fileStream.readAllBytes();
                MinerUBatchUploadTask task = createMinerUBatchTask(httpClient, fileName);
                uploadFileToMinerU(httpClient, task.uploadUrl, fileName, fileBytes);
                String fullZipUrl = waitMinerUZipUrl(httpClient, task.batchId, fileName);
                return downloadMinerUZip(httpClient, fullZipUrl);
            } catch (Exception e) {
                log.error("调用 MinerU 官方 API 异常", e);
                throw new RuntimeException("调用 MinerU 官方 API 失败: " + e.getMessage(), e);
            } finally {
                closeQuietly(fileStream);
            }
        }

        String url = fileParseApiUrl + "/file_parse";

        // 配置请求超时
        RequestConfig requestConfig = RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofMilliseconds(connectTimeout)).setResponseTimeout(Timeout.ofMilliseconds(responseTimeout)).build();

        try (CloseableHttpClient httpClient = HttpClients.custom().setDefaultRequestConfig(requestConfig).build()) {

            HttpPost httpPost = new HttpPost(url);
            httpPost.setHeader("Accept", "application/json");

            // 构建 multipart 请求体，启用 ZIP 格式和返回图片
            HttpEntity multipartEntity = MultipartEntityBuilder.create()
                    .addBinaryBody("files", fileStream, org.apache.hc.core5.http.ContentType.APPLICATION_OCTET_STREAM, fileName)
                    .addTextBody("backend", "pipeline").addTextBody("response_format_zip", "true")
                    .addTextBody("return_images", "true").addTextBody("return_model_output", "false")
                    .addTextBody("return_middle_json", "false").build();

            httpPost.setEntity(multipartEntity);

            log.info("开始调用文件解析接口（ZIP 模式）: {}", url);

            try (CloseableHttpResponse response = httpClient.execute(httpPost)) {
                int statusCode = response.getCode();
                log.info("文件解析接口响应状态码: {}", statusCode);

                HttpEntity responseEntity = response.getEntity();
                if (statusCode == 200 && responseEntity != null) {
                    // 读取响应体为字节数组（ZIP 文件）
                    byte[] zipBytes = EntityUtils.toByteArray(responseEntity);
                    log.info("文件解析接口调用成功，ZIP 文件大小: {} bytes", zipBytes.length);
                    return zipBytes;
                } else {
                    String responseBody = responseEntity != null ? EntityUtils.toString(responseEntity, "UTF-8") : "";
                    log.error("文件解析接口调用失败，状态码: {}, 响应: {}", statusCode, responseBody);
                    throw new RuntimeException("文件解析接口调用失败: HTTP " + statusCode + ", " + responseBody);
                }
            }

        } catch (Exception e) {
            log.error("调用文件解析接口异常", e);
            throw new RuntimeException("调用文件解析接口失败: " + e.getMessage(), e);
        } finally {
            closeQuietly(fileStream);
        }
    }

    /**
     * 安静关闭输入流，忽略异常
     *
     * @param inputStream 输入流
     */
    private boolean isMinerUOfficialApi() {
        return fileParseApiUrl != null && fileParseApiUrl.contains("mineru.net/api/v4");
    }

    private MinerUBatchUploadTask createMinerUBatchTask(CloseableHttpClient httpClient, String fileName) throws IOException, ParseException {
        String url = buildApiUrl("/file-urls/batch");

        JSONObject file = new JSONObject();
        file.put("name", fileName);
        file.put("is_ocr", minerUOcr);
        file.put("data_id", UUID.randomUUID().toString());

        JSONArray files = new JSONArray();
        files.add(file);

        JSONObject requestBody = new JSONObject();
        requestBody.put("enable_formula", minerUEnableFormula);
        requestBody.put("enable_table", minerUEnableTable);
        requestBody.put("language", minerULanguage);
        requestBody.put("model_version", minerUModelVersion);
        requestBody.put("files", files);

        HttpPost httpPost = new HttpPost(url);
        httpPost.setHeader("Accept", "application/json");
        httpPost.setHeader("Content-Type", "application/json");
        httpPost.setHeader("Authorization", "Bearer " + fileParseApiKey);
        httpPost.setEntity(new StringEntity(requestBody.toJSONString(), StandardCharsets.UTF_8));

        log.info("开始创建 MinerU 官方 API 解析任务: {}", fileName);

        try (CloseableHttpResponse response = httpClient.execute(httpPost)) {
            JSONObject json = readJsonResponse(response, "创建 MinerU 任务");
            JSONObject data = json.getJSONObject("data");
            String batchId = data == null ? null : data.getString("batch_id");
            if (batchId == null || batchId.isBlank()) {
                throw new RuntimeException("MinerU 创建任务响应中缺少 batch_id: " + json);
            }
            String uploadUrl = extractUploadUrl(data);
            if (uploadUrl == null || uploadUrl.isBlank()) {
                throw new RuntimeException("MinerU create task response missing file_urls: " + json);
            }

            return new MinerUBatchUploadTask(batchId, uploadUrl);
        }
    }

    private String extractUploadUrl(JSONObject data) {
        JSONArray fileUrls = data == null ? null : data.getJSONArray("file_urls");
        if (fileUrls == null || fileUrls.isEmpty()) {
            return null;
        }

        Object first = fileUrls.get(0);
        if (first instanceof String uploadUrl) {
            return uploadUrl;
        }
        if (first instanceof JSONObject fileUrl) {
            String uploadUrl = fileUrl.getString("file_url");
            if (uploadUrl == null || uploadUrl.isBlank()) {
                uploadUrl = fileUrl.getString("url");
            }
            return uploadUrl;
        }
        return null;
    }

    private void uploadFileToMinerU(CloseableHttpClient httpClient, String uploadUrl, String fileName, byte[] fileBytes) throws IOException, ParseException {
        if (uploadUrl == null || uploadUrl.isBlank()) {
            throw new RuntimeException("MinerU upload URL is empty: " + fileName);
        }

        HttpPut httpPut = new HttpPut(uploadUrl);
        httpPut.setEntity(new ByteArrayEntity(fileBytes, (org.apache.hc.core5.http.ContentType) null));

        log.info("开始上传文件到 MinerU: {}, size={} bytes", fileName, fileBytes.length);

        try (CloseableHttpResponse response = httpClient.execute(httpPut)) {
            int statusCode = response.getCode();
            if (statusCode < 200 || statusCode >= 300) {
                HttpEntity responseEntity = response.getEntity();
                String responseBody = responseEntity == null ? "" : EntityUtils.toString(responseEntity, StandardCharsets.UTF_8);
                throw new RuntimeException("MinerU 文件上传失败: HTTP " + statusCode + ", " + responseBody);
            }
        }
    }

    private String waitMinerUZipUrl(CloseableHttpClient httpClient, String batchId, String fileName) throws IOException, InterruptedException, ParseException {
        for (int i = 0; i < maxPollTimes; i++) {
            JSONObject result = queryMinerUBatchResult(httpClient, batchId);
            JSONObject data = result.getJSONObject("data");
            JSONArray extractResults = data == null ? null : data.getJSONArray("extract_result");
            if (extractResults == null || extractResults.isEmpty()) {
                throw new RuntimeException("MinerU 查询结果为空: " + result);
            }

            JSONObject extractResult = extractResults.getJSONObject(0);
            String state = extractResult.getString("state");
            String errMsg = extractResult.getString("err_msg");
            log.info("MinerU 解析状态: fileName={}, state={}, poll={}/{}", fileName, state, i + 1, maxPollTimes);

            if ("done".equalsIgnoreCase(state)) {
                String fullZipUrl = extractResult.getString("full_zip_url");
                if (fullZipUrl == null || fullZipUrl.isBlank()) {
                    throw new RuntimeException("MinerU 解析完成但 full_zip_url 为空: " + result);
                }
                return fullZipUrl;
            }

            if ("failed".equalsIgnoreCase(state)) {
                throw new RuntimeException("MinerU 解析失败: " + errMsg);
            }

            Thread.sleep(pollIntervalMs);
        }

        throw new RuntimeException("MinerU 解析超时: batchId=" + batchId + ", fileName=" + fileName);
    }

    private JSONObject queryMinerUBatchResult(CloseableHttpClient httpClient, String batchId) throws IOException, ParseException {
        String url = buildApiUrl("/extract-results/batch/" + batchId);
        HttpGet httpGet = new HttpGet(url);
        httpGet.setHeader("Accept", "application/json");
        httpGet.setHeader("Authorization", "Bearer " + fileParseApiKey);

        try (CloseableHttpResponse response = httpClient.execute(httpGet)) {
            return readJsonResponse(response, "查询 MinerU 任务");
        }
    }

    private byte[] downloadMinerUZip(CloseableHttpClient httpClient, String fullZipUrl) throws IOException, ParseException {
        HttpGet httpGet = new HttpGet(fullZipUrl);
        log.info("开始下载 MinerU 解析结果 ZIP");

        try (CloseableHttpResponse response = httpClient.execute(httpGet)) {
            int statusCode = response.getCode();
            HttpEntity responseEntity = response.getEntity();
            if (statusCode >= 200 && statusCode < 300 && responseEntity != null) {
                byte[] zipBytes = EntityUtils.toByteArray(responseEntity);
                log.info("MinerU 解析结果 ZIP 下载完成, size={} bytes", zipBytes.length);
                return zipBytes;
            }

            String responseBody = responseEntity == null ? "" : EntityUtils.toString(responseEntity, StandardCharsets.UTF_8);
            throw new RuntimeException("MinerU ZIP 下载失败: HTTP " + statusCode + ", " + responseBody);
        }
    }

    private static class MinerUBatchUploadTask {
        private final String batchId;
        private final String uploadUrl;

        private MinerUBatchUploadTask(String batchId, String uploadUrl) {
            this.batchId = batchId;
            this.uploadUrl = uploadUrl;
        }
    }

    private JSONObject readJsonResponse(CloseableHttpResponse response, String action) throws IOException, ParseException {
        int statusCode = response.getCode();
        HttpEntity responseEntity = response.getEntity();
        String responseBody = responseEntity == null ? "" : EntityUtils.toString(responseEntity, StandardCharsets.UTF_8);
        if (statusCode < 200 || statusCode >= 300) {
            throw new RuntimeException(action + "失败: HTTP " + statusCode + ", " + responseBody);
        }

        JSONObject json = JSON.parseObject(responseBody);
        Integer code = json.getInteger("code");
        if (code != null && code != 0) {
            throw new RuntimeException(action + "失败: " + responseBody);
        }

        return json;
    }

    private String extractMarkdownFromZip(byte[] zipBytes) throws IOException {
        String firstMarkdown = null;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory() && entry.getName().toLowerCase().endsWith(".md")) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    zis.transferTo(baos);
                    String markdown = baos.toString(StandardCharsets.UTF_8);
                    if (entry.getName().endsWith("/full.md") || "full.md".equals(entry.getName())) {
                        return markdown;
                    }
                    if (firstMarkdown == null) {
                        firstMarkdown = markdown;
                    }
                }
                zis.closeEntry();
            }
        }

        if (firstMarkdown == null) {
            throw new RuntimeException("MinerU ZIP 结果中未找到 Markdown 文件");
        }
        return firstMarkdown;
    }

    private String buildApiUrl(String path) {
        String baseUrl = fileParseApiUrl.endsWith("/") ? fileParseApiUrl.substring(0, fileParseApiUrl.length() - 1) : fileParseApiUrl;
        return baseUrl + path;
    }

    private String buildApiFileName(String originalFileName) {
        String extension = "";
        int dotIndex = originalFileName == null ? -1 : originalFileName.lastIndexOf('.');
        if (dotIndex >= 0 && dotIndex < originalFileName.length() - 1) {
            extension = originalFileName.substring(dotIndex).toLowerCase();
        }
        return "document-" + Integer.toUnsignedString(originalFileName == null ? 0 : originalFileName.hashCode()) + extension;
    }

    private void closeQuietly(InputStream inputStream) {
        if (inputStream != null) {
            try {
                inputStream.close();
            } catch (Exception ignored) {
                // 忽略关闭异常
            }
        }
    }
}
