package com.autotest.service.impl;

import com.autotest.dto.FtpImportRequest;
import com.autotest.dto.FtpImportResult;
import com.autotest.entity.ResourceFile;
import com.autotest.mapper.ResourceFileMapper;
import com.autotest.service.FtpFileService;
import com.autotest.service.ResourceFileService;
import com.autotest.util.FileTypeUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.DigestUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 资源文件服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResourceFileServiceImpl implements ResourceFileService {

    private final ResourceFileMapper resourceFileMapper;
    private final FtpFileService ftpFileService;

    @Value("${autotest.storage.resources-path}")
    private String storageBasePath;

    @Override
    public ResourceFile upload(MultipartFile file, String fileType, String category, String description) throws IOException {
        // 计算 MD5
        String checksum = DigestUtils.md5DigestAsHex(file.getInputStream());

        // 检查是否已存在
        ResourceFile existing = resourceFileMapper.findByChecksum(checksum);
        if (existing != null) {
            throw new RuntimeException("文件已存在：" + existing.getName() + "（MD5: " + checksum + "）");
        }

        String originalFilename = file.getOriginalFilename();
        Path filePath = resolveStoragePath(originalFilename);
        Files.createDirectories(filePath.getParent());
        file.transferTo(filePath.toFile());

        return insertRecord(originalFilename, relativize(filePath), file.getSize(),
                fileType, category, checksum, description, "system");
    }

    @Override
    public FtpImportResult importFromFtp(FtpImportRequest request) throws IOException {
        FtpFileService.Target target = ftpFileService.parse(
                request.getUrl(), request.getUsername(), request.getPassword());
        long startedAt = System.currentTimeMillis();

        // 先落到存储目录里的临时名，算完 MD5 确认要入库了才挪进正式路径：
        // 半途失败（断连、截断、磁盘满）留下的是 .part，不会污染正式文件
        Path tmpDir = Paths.get(storageBasePath, ".ftp-tmp");
        Files.createDirectories(tmpDir);
        Path part = tmpDir.resolve(UUID.randomUUID() + "_" + target.fileName() + ".part");

        FtpImportResult result = new FtpImportResult();
        result.setSource("ftp://" + target.host() + ":" + target.port() + target.path());
        try {
            long size = ftpFileService.download(target, part);
            String checksum;
            try (InputStream in = Files.newInputStream(part)) {
                checksum = DigestUtils.md5DigestAsHex(in);
            }

            ResourceFile existing = resourceFileMapper.findByChecksum(checksum);
            if (existing != null) {
                log.info("FTP 导入命中已有资源: {} -> id={}, md5={}", target.path(), existing.getId(), checksum);
                result.setResource(existing);
                result.setReused(true);
                result.setDownloadedBytes(size);
                result.setElapsedMs(System.currentTimeMillis() - startedAt);
                return result;
            }

            Path stored = resolveStoragePath(target.fileName());
            Files.createDirectories(stored.getParent());
            Files.move(part, stored, StandardCopyOption.REPLACE_EXISTING);
            // move 成功后再标空，免得 finally 把已经入库的文件删掉
            part = null;

            ResourceFile rf = insertRecord(target.fileName(), relativize(stored), size,
                    FileTypeUtil.normalize(request.getFileType(), target.fileName()),
                    request.getCategory(), checksum, request.getDescription(), "ftp");
            result.setResource(rf);
            result.setReused(false);
            result.setDownloadedBytes(size);
            result.setElapsedMs(System.currentTimeMillis() - startedAt);
            log.info("FTP 导入资源成功: id={}, name={}, size={}, 耗时 {} ms",
                    rf.getId(), rf.getName(), size, result.getElapsedMs());
            return result;
        } finally {
            if (part != null) {
                Files.deleteIfExists(part);
            }
        }
    }

    /** yyyy/MM/dd/UUID_原名，与浏览器上传同一路径口径 */
    private Path resolveStoragePath(String name) {
        String datePath = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy/MM/dd"));
        String storageName = UUID.randomUUID().toString() + "_" + name;
        return Paths.get(storageBasePath, datePath, storageName);
    }

    private String relativize(Path stored) {
        return Paths.get(storageBasePath).toAbsolutePath().normalize()
                .relativize(stored.toAbsolutePath().normalize()).toString().replace("\\", "/");
    }

    /** fileType 由调用方定：浏览器上传沿用界面选的值，FTP 导入按扩展名推断 */
    private ResourceFile insertRecord(String name, String storagePath, long size, String fileType,
                                      String category, String checksum, String description, String createdBy) {
        ResourceFile resourceFile = new ResourceFile();
        resourceFile.setName(name);
        resourceFile.setStoragePath(storagePath);
        resourceFile.setFileSize(size);
        resourceFile.setFileType(fileType);
        resourceFile.setCategory(category);
        resourceFile.setChecksum(checksum);
        resourceFile.setDescription(description);
        resourceFile.setCreatedBy(createdBy); // TODO: 从上下文获取当前用户
        resourceFile.setCreatedAt(LocalDateTime.now());
        resourceFile.setUpdatedAt(LocalDateTime.now());
        resourceFileMapper.insert(resourceFile);
        log.info("登记资源文件: id={}, name={}, size={}, checksum={}, createdBy={}",
                resourceFile.getId(), name, size, checksum, createdBy);
        return resourceFile;
    }

    @Override
    public Page<ResourceFile> getPage(int pageNum, int pageSize, String name, String fileType, String category) {
        Page<ResourceFile> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<ResourceFile> wrapper = new LambdaQueryWrapper<>();

        if (name != null && !name.isEmpty()) {
            wrapper.like(ResourceFile::getName, name);
        }
        if (fileType != null && !fileType.isEmpty()) {
            wrapper.eq(ResourceFile::getFileType, fileType);
        }
        if (category != null && !category.isEmpty()) {
            wrapper.eq(ResourceFile::getCategory, category);
        }

        wrapper.orderByDesc(ResourceFile::getCreatedAt);

        return resourceFileMapper.selectPage(page, wrapper);
    }

    @Override
    public ResourceFile getById(Long id) {
        return resourceFileMapper.selectById(id);
    }

    @Override
    public ResourceFile getByChecksum(String checksum) {
        return resourceFileMapper.findByChecksum(checksum);
    }

    @Override
    public void delete(Long id) {
        ResourceFile resourceFile = resourceFileMapper.selectById(id);
        if (resourceFile == null) {
            throw new RuntimeException("资源文件不存在: " + id);
        }

        // 删除物理文件
        try {
            Path filePath = Paths.get(storageBasePath, resourceFile.getStoragePath());
            Files.deleteIfExists(filePath);
            log.info("删除资源文件: {}", filePath);
        } catch (IOException e) {
            log.warn("删除资源文件失败: {}", e.getMessage());
        }

        // 删除数据库记录
        resourceFileMapper.deleteById(id);
    }

    @Override
    public byte[] getFileContent(Long id) throws IOException {
        ResourceFile resourceFile = resourceFileMapper.selectById(id);
        if (resourceFile == null) {
            throw new RuntimeException("资源文件不存在: " + id);
        }

        Path filePath = Paths.get(storageBasePath, resourceFile.getStoragePath());
        return Files.readAllBytes(filePath);
    }

    @Override
    public String getStoragePath(Long id) {
        ResourceFile resourceFile = resourceFileMapper.selectById(id);
        if (resourceFile == null) {
            throw new RuntimeException("资源文件不存在: " + id);
        }
        return Paths.get(storageBasePath, resourceFile.getStoragePath()).toString();
    }
}
