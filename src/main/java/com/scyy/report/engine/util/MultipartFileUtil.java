package com.scyy.report.engine.util;

import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * MultipartFile 工具类
 * 用于从字节数组或 Base64 创建 MultipartFile
 */
public class MultipartFileUtil {

    /**
     * 从字节数组创建 MultipartFile
     */
    public static MultipartFile create(byte[] bytes, String name, String contentType) {
        return new ByteArrayMultipartFile(bytes, name, contentType);
    }

    /**
     * 从 Base64 字符串创建 MultipartFile
     */
    public static MultipartFile createFromBase64(String base64, String filename) {
        // 处理 Data URI 格式
        if (base64.contains(",")) {
            base64 = base64.split(",")[1];
        }

        byte[] bytes = java.util.Base64.getDecoder().decode(base64);
        String type = getImageContentType(filename);

        return new ByteArrayMultipartFile(bytes, filename, type);
    }

    /**
     * 根据文件名获取图片类型
     */
    public static String getImageContentType(String filename) {
        if (filename == null) return "image/png";
        String lower = filename.toLowerCase();
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".bmp")) return "image/bmp";
        if (lower.endsWith(".tiff")) return "image/tiff";
        if (lower.endsWith(".webp")) return "image/webp";
        return "image/png";
    }

    /**
     * 简单的 ByteArray MultipartFile 实现
     */
    private static class ByteArrayMultipartFile implements MultipartFile {
        private final byte[] bytes;
        private final String name;
        private final String contentType;

        public ByteArrayMultipartFile(byte[] bytes, String name, String contentType) {
            this.bytes = bytes;
            this.name = name;
            this.contentType = contentType;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getOriginalFilename() {
            return name;
        }

        @Override
        public String getContentType() {
            return contentType;
        }

        @Override
        public boolean isEmpty() {
            return bytes == null || bytes.length == 0;
        }

        @Override
        public long getSize() {
            return bytes != null ? bytes.length : 0;
        }

        @Override
        public byte[] getBytes() throws IOException {
            return bytes;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return new ByteArrayInputStream(bytes);
        }

        @Override
        public void transferTo(java.io.File dest) throws IOException, IllegalStateException {
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(dest)) {
                fos.write(bytes);
            }
        }
    }
}
