package com.financeos.api.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportCommitResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportPreviewResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportReadResponse;
import com.financeos.core.exception.ValidationException;
import com.financeos.domain.ingestion.table.TableImportMapping;
import com.financeos.domain.ingestion.table.TableImportService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.UUID;

/**
 * Manual Excel/CSV import into a wallet or cash account with the user's own column mapping. Stateless: every call
 * carries the file (and the Excel password when it has one); preview and commit also carry the mapping as JSON.
 */
@RestController
@RequestMapping("/api/v1/accounts/{accountId}/table-import")
public class TableImportController {

    private final TableImportService service;
    private final ObjectMapper objectMapper;

    public TableImportController(TableImportService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @PostMapping(value = "/read", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public TableImportReadResponse read(@PathVariable UUID accountId,
                                        @RequestPart("file") MultipartFile file,
                                        @RequestParam(value = "password", required = false) String password) {
        return service.read(accountId, file.getOriginalFilename(), bytes(file), password);
    }

    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public TableImportPreviewResponse preview(@PathVariable UUID accountId,
                                              @RequestPart("file") MultipartFile file,
                                              @RequestParam(value = "password", required = false) String password,
                                              @RequestParam("mapping") String mapping) {
        return service.preview(accountId, file.getOriginalFilename(), bytes(file), password, mapping(mapping));
    }

    @PostMapping(value = "/commit", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public TableImportCommitResponse commit(@PathVariable UUID accountId,
                                            @RequestPart("file") MultipartFile file,
                                            @RequestParam(value = "password", required = false) String password,
                                            @RequestParam("mapping") String mapping) {
        return service.commit(accountId, file.getOriginalFilename(), bytes(file), password, mapping(mapping));
    }

    private static byte[] bytes(MultipartFile file) {
        if (file.getSize() > TableImportService.MAX_BYTES) {
            throw new ValidationException("The file is larger than 5 MB.");
        }
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new ValidationException("Failed to read uploaded file: " + file.getOriginalFilename());
        }
    }

    private TableImportMapping mapping(String json) {
        try {
            return objectMapper.readValue(json, TableImportMapping.class);
        } catch (IOException e) {
            throw new ValidationException("The column mapping is not valid.");
        }
    }
}
