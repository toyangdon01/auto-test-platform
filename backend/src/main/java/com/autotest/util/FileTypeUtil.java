package com.autotest.util;

import java.util.List;
import java.util.Locale;

/**
 * 资源库的 fileType 口径：库里只认这几个值，缺省时按扩展名推断。
 */
public final class FileTypeUtil {

    public static final List<String> FILE_TYPES = List.of("binary", "rpm", "tar", "zip", "config", "other");

    private FileTypeUtil() {
    }

    /** fileType 给了合法值就用它，否则按文件名后缀推断，兜底 other */
    public static String normalize(String fileType, String name) {
        if (fileType != null && !fileType.isBlank()) {
            String v = fileType.trim().toLowerCase(Locale.ROOT);
            return FILE_TYPES.contains(v) ? v : "other";
        }
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".rpm")) {
            return "rpm";
        }
        if (n.endsWith(".tar") || n.endsWith(".tar.gz") || n.endsWith(".tgz")
                || n.endsWith(".tar.xz") || n.endsWith(".txz") || n.endsWith(".tar.bz2")) {
            return "tar";
        }
        if (n.endsWith(".zip")) {
            return "zip";
        }
        if (n.endsWith(".conf") || n.endsWith(".cfg") || n.endsWith(".ini") || n.endsWith(".properties")) {
            return "config";
        }
        return "other";
    }
}
