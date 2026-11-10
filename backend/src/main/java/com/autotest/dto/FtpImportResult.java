package com.autotest.dto;

import com.autotest.entity.ResourceFile;
import lombok.Data;

/**
 * 从 FTP 拉文件入资源库的结果
 */
@Data
public class FtpImportResult {

    /** 入库（或复用）的资源记录 */
    private ResourceFile resource;

    /** 库里已有同 MD5 的文件时为 true，此时不会占第二份磁盘 */
    private boolean reused;

    /** 本次实际从 FTP 收到的字节数，复用已有记录时为 0 */
    private long downloadedBytes;

    /** 整个导入耗时（含下载与算 MD5） */
    private long elapsedMs;

    /** 来源，形如 ftp://ftp.example.com:21/data/a.tar.xz，不含账号密码 */
    private String source;
}
