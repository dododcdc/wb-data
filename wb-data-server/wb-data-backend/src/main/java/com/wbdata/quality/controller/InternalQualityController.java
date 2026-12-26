package com.wbdata.quality.controller;

import com.wbdata.quality.dto.QualityExecuteRequest;
import com.wbdata.quality.service.QualityExecutionService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/internal/offline/quality")
@RequiredArgsConstructor
public class InternalQualityController {

    static final String INTERNAL_TOKEN_HEADER = "X-WB-Data-Internal-Token";

    private final QualityExecutionService qualityExecutionService;

    @PostMapping(value = "/execute", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> execute(
            @RequestHeader(value = INTERNAL_TOKEN_HEADER, required = false) String internalToken,
            @RequestBody QualityExecuteRequest request) {
        QualityExecutionService.InternalExecutionOutcome outcome =
                qualityExecutionService.executeFromKestra(internalToken, request);
        HttpStatus status = outcome.blocked() ? HttpStatus.UNPROCESSABLE_ENTITY : HttpStatus.OK;
        return ResponseEntity.status(status)
                .contentType(MediaType.TEXT_PLAIN)
                .body(outcome.logOutput());
    }
}
