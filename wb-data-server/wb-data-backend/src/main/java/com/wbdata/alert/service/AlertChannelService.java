package com.wbdata.alert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wbdata.alert.config.AlertProperties;
import com.wbdata.alert.dto.AlertChannelRequest;
import com.wbdata.alert.dto.AlertChannelResponse;
import com.wbdata.alert.dto.AlertChannelTestResponse;
import com.wbdata.alert.entity.WbAlertChannel;
import com.wbdata.alert.entity.WbAlertDeliveryLog;
import com.wbdata.alert.entity.WbAlertRule;
import com.wbdata.alert.enums.AlertChannelType;
import com.wbdata.alert.enums.AlertDeliveryStatus;
import com.wbdata.alert.enums.AlertEventType;
import com.wbdata.alert.mapper.WbAlertChannelMapper;
import com.wbdata.alert.mapper.WbAlertDeliveryLogMapper;
import com.wbdata.alert.mapper.WbAlertRuleMapper;
import com.wbdata.alert.sender.AlertEndpointValidator;
import com.wbdata.alert.sender.AlertMessage;
import com.wbdata.alert.sender.AlertPayloadFormatter;
import com.wbdata.alert.sender.AlertSendResult;
import com.wbdata.alert.sender.AlertWebhookSender;
import com.wbdata.common.crypto.SecretCryptoService;
import com.wbdata.common.observability.SecurityAuditLogger;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AlertChannelService {

    private final WbAlertChannelMapper channelMapper;
    private final WbAlertRuleMapper ruleMapper;
    private final WbAlertDeliveryLogMapper deliveryLogMapper;
    private final SecretCryptoService secretCryptoService;
    private final AlertProperties alertProperties;
    private final AlertWebhookSender webhookSender;
    private final AlertJsonCodec jsonCodec;

    public record DecryptedChannel(
            Long id,
            String name,
            AlertChannelType channelType,
            String endpointUrl,
            @Nullable String secret,
            boolean enabled
    ) {
    }

    public List<AlertChannelResponse> listChannels(Long groupId) {
        List<WbAlertChannel> channels = channelMapper.selectList(new LambdaQueryWrapper<WbAlertChannel>()
                .eq(WbAlertChannel::getGroupId, groupId)
                .orderByDesc(WbAlertChannel::getUpdatedAt)
                .orderByDesc(WbAlertChannel::getId));
        Map<Long, Integer> refCounts = countRuleReferences(groupId);
        return channels.stream()
                .map(channel -> toResponse(channel, refCounts.getOrDefault(channel.getId(), 0)))
                .toList();
    }

    @Transactional
    public AlertChannelResponse createChannel(Long groupId, Long actorUserId, AlertChannelRequest request) {
        String name = normalizeName(request.name());
        AlertChannelType channelType = requireChannelType(request.channelType());
        if (request.endpointUrl() == null || request.endpointUrl().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Webhook 地址不能为空");
        }
        AlertEndpointValidator.validateAndParse(request.endpointUrl(), alertProperties.isAllowPrivateNetwork());
        ensureUniqueName(groupId, name, null);

        LocalDateTime now = LocalDateTime.now();
        WbAlertChannel entity = new WbAlertChannel();
        entity.setGroupId(groupId);
        entity.setName(name);
        entity.setChannelType(channelType.name());
        entity.setEndpointUrlEnc(secretCryptoService.encrypt(request.endpointUrl().trim()));
        if (request.secret() != null && !request.secret().isBlank()) {
            entity.setSecretEnc(secretCryptoService.encrypt(request.secret().trim()));
        }
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setCreatedBy(actorUserId);
        entity.setUpdatedBy(actorUserId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        try {
            channelMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "通知渠道名称已存在：" + name);
        }

        SecurityAuditLogger.record("alert.channel.create", actorUserId, "group:" + groupId + "/channel:" + entity.getId(),
                "SUCCESS", "name=" + name + ",type=" + channelType.name());
        return toResponse(entity, 0);
    }

    @Transactional
    public AlertChannelResponse updateChannel(Long groupId, Long actorUserId, Long channelId, AlertChannelRequest request) {
        WbAlertChannel existing = requireChannel(groupId, channelId);
        String name = normalizeName(request.name());
        AlertChannelType channelType = requireChannelType(request.channelType());
        ensureUniqueName(groupId, name, channelId);

        existing.setName(name);
        existing.setChannelType(channelType.name());
        if (request.endpointUrl() != null && !request.endpointUrl().isBlank()) {
            AlertEndpointValidator.validateAndParse(request.endpointUrl(), alertProperties.isAllowPrivateNetwork());
            existing.setEndpointUrlEnc(secretCryptoService.encrypt(request.endpointUrl().trim()));
        }
        if (Boolean.TRUE.equals(request.clearSecret())) {
            existing.setSecretEnc(null);
        } else if (request.secret() != null && !request.secret().isBlank()) {
            existing.setSecretEnc(secretCryptoService.encrypt(request.secret().trim()));
        }
        if (request.enabled() != null) {
            existing.setEnabled(request.enabled());
        }
        existing.setUpdatedBy(actorUserId);
        existing.setUpdatedAt(LocalDateTime.now());

        try {
            channelMapper.updateById(existing);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "通知渠道名称已存在：" + name);
        }

        SecurityAuditLogger.record("alert.channel.update", actorUserId, "group:" + groupId + "/channel:" + channelId,
                "SUCCESS", "name=" + name + ",type=" + channelType.name() + ",enabled=" + existing.getEnabled());
        int refCount = countRuleReferences(groupId).getOrDefault(channelId, 0);
        return toResponse(existing, refCount);
    }

    @Transactional
    public void deleteChannel(Long groupId, Long actorUserId, Long channelId) {
        WbAlertChannel existing = requireChannel(groupId, channelId);
        List<String> referencingRules = ruleMapper.selectList(new LambdaQueryWrapper<WbAlertRule>()
                        .eq(WbAlertRule::getGroupId, groupId))
                .stream()
                .filter(rule -> jsonCodec.readLongList(rule.getChannelIdsJson()).contains(channelId))
                .map(WbAlertRule::getName)
                .toList();
        if (!referencingRules.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "该通知渠道正被以下告警规则引用，请先解绑后再删除：" + String.join("、", referencingRules)
            );
        }
        channelMapper.deleteById(channelId);
        SecurityAuditLogger.record("alert.channel.delete", actorUserId, "group:" + groupId + "/channel:" + channelId,
                "SUCCESS", "name=" + existing.getName());
    }

    public AlertChannelTestResponse testChannel(Long groupId, Long actorUserId, String groupName, Long channelId) {
        WbAlertChannel entity = requireChannel(groupId, channelId);
        DecryptedChannel decrypted = decryptChannel(entity);

        Instant nowInstant = Instant.now();
        LocalDateTime now = LocalDateTime.now();
        AlertMessage testMessage = new AlertMessage(
                AlertEventType.TEST,
                "【WB Data 测试通知】通知渠道连通性验证",
                "通知渠道「" + decrypted.name() + "」配置校验成功。",
                groupName,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                null,
                "这是一条由项目组管理员发起的测试告警消息，收到此消息说明通知渠道可正常送达。",
                null,
                nowInstant
        );

        AlertPayloadFormatter.PreparedRequest prepared = webhookSender.prepare(
                decrypted.channelType(),
                decrypted.endpointUrl(),
                decrypted.secret(),
                testMessage
        );
        AlertSendResult result = webhookSender.send(decrypted.channelType(), prepared);

        WbAlertDeliveryLog logEntry = new WbAlertDeliveryLog();
        logEntry.setGroupId(groupId);
        logEntry.setRuleId(null);
        logEntry.setRuleNameSnapshot("渠道测试发送");
        logEntry.setChannelId(decrypted.id());
        logEntry.setChannelNameSnapshot(decrypted.name());
        logEntry.setChannelType(decrypted.channelType().name());
        logEntry.setEventType(AlertEventType.TEST.name());
        logEntry.setDedupKey("test:" + groupId + ":" + channelId + ":" + UUID.randomUUID());
        logEntry.setStatus(result.success() ? AlertDeliveryStatus.SUCCESS.name() : AlertDeliveryStatus.FAILED.name());
        logEntry.setRetryCount(0);
        logEntry.setHttpStatus(result.httpStatus());
        logEntry.setErrorMessage(result.errorMessage());
        logEntry.setPayloadSummary(prepared.payloadSummary());
        logEntry.setTriggeredAt(now);
        logEntry.setSentAt(LocalDateTime.now());
        logEntry.setCreatedAt(now);
        deliveryLogMapper.insert(logEntry);

        SecurityAuditLogger.record("alert.channel.test", actorUserId, "group:" + groupId + "/channel:" + channelId,
                result.success() ? "SUCCESS" : "FAILED",
                "httpStatus=" + result.httpStatus());

        String feedback = result.success()
                ? "测试消息已发送成功"
                : (result.errorMessage() != null && !result.errorMessage().isBlank() ? result.errorMessage() : "测试消息发送失败");
        return new AlertChannelTestResponse(result.success(), result.httpStatus(), feedback, logEntry.getId());
    }

    public Map<Long, WbAlertChannel> findChannelMapByGroup(Long groupId) {
        List<WbAlertChannel> channels = channelMapper.selectList(new LambdaQueryWrapper<WbAlertChannel>()
                .eq(WbAlertChannel::getGroupId, groupId));
        Map<Long, WbAlertChannel> map = new HashMap<>();
        for (WbAlertChannel channel : channels) {
            map.put(channel.getId(), channel);
        }
        return map;
    }

    public DecryptedChannel decryptChannel(WbAlertChannel entity) {
        AlertChannelType type = requireChannelType(entity.getChannelType());
        String endpointUrl = secretCryptoService.decrypt(entity.getEndpointUrlEnc());
        String secret = entity.getSecretEnc() == null || entity.getSecretEnc().isBlank()
                ? null
                : secretCryptoService.decrypt(entity.getSecretEnc());
        return new DecryptedChannel(
                entity.getId(),
                entity.getName(),
                type,
                endpointUrl,
                secret,
                Boolean.TRUE.equals(entity.getEnabled())
        );
    }

    private WbAlertChannel requireChannel(Long groupId, Long channelId) {
        WbAlertChannel entity = channelMapper.selectOne(new LambdaQueryWrapper<WbAlertChannel>()
                .eq(WbAlertChannel::getId, channelId)
                .eq(WbAlertChannel::getGroupId, groupId));
        if (entity == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "通知渠道不存在");
        }
        return entity;
    }

    private void ensureUniqueName(Long groupId, String name, @Nullable Long excludeId) {
        LambdaQueryWrapper<WbAlertChannel> query = new LambdaQueryWrapper<WbAlertChannel>()
                .eq(WbAlertChannel::getGroupId, groupId)
                .eq(WbAlertChannel::getName, name);
        if (excludeId != null) {
            query.ne(WbAlertChannel::getId, excludeId);
        }
        if (channelMapper.exists(query)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "通知渠道名称已存在：" + name);
        }
    }

    private Map<Long, Integer> countRuleReferences(Long groupId) {
        List<WbAlertRule> rules = ruleMapper.selectList(new LambdaQueryWrapper<WbAlertRule>()
                .eq(WbAlertRule::getGroupId, groupId));
        Map<Long, Integer> counts = new HashMap<>();
        for (WbAlertRule rule : rules) {
            for (Long channelId : jsonCodec.readLongList(rule.getChannelIdsJson())) {
                counts.merge(channelId, 1, Integer::sum);
            }
        }
        return counts;
    }

    private AlertChannelResponse toResponse(WbAlertChannel entity, int referencedRuleCount) {
        String maskedUrl;
        try {
            maskedUrl = AlertEndpointValidator.maskEndpointUrl(secretCryptoService.decrypt(entity.getEndpointUrlEnc()));
        } catch (RuntimeException ex) {
            maskedUrl = "****";
        }
        return new AlertChannelResponse(
                entity.getId(),
                entity.getGroupId(),
                entity.getName(),
                entity.getChannelType(),
                maskedUrl,
                entity.getSecretEnc() != null && !entity.getSecretEnc().isBlank(),
                Boolean.TRUE.equals(entity.getEnabled()),
                referencedRuleCount,
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    private static String normalizeName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "渠道名称不能为空");
        }
        return raw.trim();
    }

    private static AlertChannelType requireChannelType(String raw) {
        AlertChannelType parsed = AlertChannelType.parse(raw);
        if (parsed == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的渠道类型：" + raw);
        }
        return parsed;
    }
}
