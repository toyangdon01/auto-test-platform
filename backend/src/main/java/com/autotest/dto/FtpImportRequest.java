package com.autotest.dto;

import lombok.Data;

/**
 * 从 FTP 服务器取文件入资源库的请求
 */
@Data
public class FtpImportRequest {

    /** ftp://[user[:pass]@]host[:port]/path/to/file，路径里可以有中文或写成 %XX 转义 */
    private String url;

    /** 账号，填了就忽略 URL 里的 userinfo；URL 里也没有时按 anonymous */
    private String username;

    /** 密码，只在填了 username 时生效 */
    private String password;

    /** 文件类型，留空按扩展名推断（binary/rpm/tar/zip/config/other） */
    private String fileType;

    /** 分类，与脚本包分类一致，如 cpu/database */
    private String category;

    /** 描述 */
    private String description;
}
