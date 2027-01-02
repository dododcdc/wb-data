package com.wbdata.parameter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wbdata.parameter.dto.ParameterDefinitionRequest;
import com.wbdata.parameter.dto.ParameterPreviewRequest;
import com.wbdata.parameter.dto.ParameterPreviewResponse;
import com.wbdata.parameter.entity.WbParameterDefinition;
import com.wbdata.parameter.entity.WbParameterGroup;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParameterDefinitionSupportTest {

    private final ParameterDefinitionSupport support = new ParameterDefinitionSupport(null, new ObjectMapper());

    @Test
    void normalizesAndPreviewsConstantEnvFallbackAndSystemTime() {
        List<ParameterDefinitionSupport.CanonicalDefinition> canonical = support.normalizeDefinitions(List.of(
                new ParameterDefinitionRequest("biz_date", "SYSTEM_TIME", null, null, "PLANNED_TIME", "yyyy-MM-dd", -1, "T-1", 1),
                new ParameterDefinitionRequest("db_name", "CONSTANT", "prod_dw", Map.of("dev", "dev_dw"), null, null, null, "target db", 0)
        ));

        assertEquals(List.of("db_name", "biz_date"), canonical.stream().map(ParameterDefinitionSupport.CanonicalDefinition::key).toList());

        List<WbParameterDefinition> entities = canonical.stream()
                .map(def -> support.toEntity(42L, def))
                .toList();
        assertEquals(canonical, support.canonicalizeEntities(entities));

        WbParameterGroup group = new WbParameterGroup();
        group.setId(42L);
        group.setVersion(3);

        ParameterPreviewResponse preview = support.preview(
                group,
                entities,
                new ParameterPreviewRequest(
                        null,
                        LocalDateTime.of(2027, 1, 2, 1, 15),
                        "Asia/Shanghai",
                        Map.of(),
                        "staging"
                )
        );

        assertEquals(42L, preview.parameterGroupId());
        assertEquals("staging", preview.envCode());
        assertEquals(2, preview.values().size());
        // staging not in envValues {dev=dev_dw} -> falls back to prod constant
        assertEquals("prod_dw", preview.values().get(0).value());
        assertTrue(preview.values().get(0).fallbackToProd());
        assertEquals("2027-01-01", preview.values().get(1).value());
        assertFalse(preview.values().get(1).overridden());
    }

    @Test
    void rejectsReservedPrefixAndDuplicateKeys() {
        assertThrows(ResponseStatusException.class, () -> support.normalizeDefinitions(List.of(
                new ParameterDefinitionRequest("wbdata_internal", "CONSTANT", "1", null, null, null, null, null, 0)
        )));
        assertThrows(ResponseStatusException.class, () -> support.normalizeDefinitions(List.of(
                new ParameterDefinitionRequest("dup", "CONSTANT", "1", null, null, null, null, null, 0),
                new ParameterDefinitionRequest("dup", "CONSTANT", "2", null, null, null, null, null, 1)
        )));
    }
}
