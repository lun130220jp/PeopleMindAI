package com.peoplemind.ai.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Document file storage and upload limits, bound from {@code peoplemind.storage}.
 *
 * @param path                 root of the private document volume (never exposed by Nginx)
 * @param maxUploadSize        maximum file size (derived from {@code MAX_UPLOAD_MB})
 * @param maxPdfPages          maximum PDF pages
 * @param maxExtractedChars    maximum extracted text characters
 * @param maxArchiveEntries    maximum entries in a DOCX (ZIP) container
 * @param maxArchiveExpandedBytes maximum total uncompressed size of a DOCX container
 * @param maxCompressionRatio  maximum uncompressed / compressed ratio of a single ZIP entry (zip bomb guard)
 */
@ConfigurationProperties(prefix = "peoplemind.storage")
public record StorageProperties(String path, DataSize maxUploadSize, int maxPdfPages, int maxExtractedChars,
        int maxArchiveEntries, long maxArchiveExpandedBytes, int maxCompressionRatio) {
}
