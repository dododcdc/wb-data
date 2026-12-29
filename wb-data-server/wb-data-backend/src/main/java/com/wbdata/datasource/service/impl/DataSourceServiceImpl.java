package com.wbdata.datasource.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.wbdata.common.crypto.SecretCryptoService;
import com.wbdata.datasource.dto.DataSourceSearchQuery;
import com.wbdata.datasource.dto.TestConnectionRequest;
import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.mapper.DataSourceMapper;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourceConnectionPoolManager;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceEndpointValidator;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.ConnectionTestResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.Serializable;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class DataSourceServiceImpl extends ServiceImpl<DataSourceMapper, DataSource> implements DataSourceService {

    private final DataSourcePluginRegistry pluginRegistry;
    private final DataSourceConnectionPoolManager poolManager;
    private final DataSourceConnectionInfoFactory connectionInfoFactory;
    private final SecretCryptoService secretCryptoService;
    @Nullable
    private final DataSourceEndpointValidator endpointValidator;

    @Autowired
    public DataSourceServiceImpl(DataSourcePluginRegistry pluginRegistry,
                                 DataSourceConnectionPoolManager poolManager,
                                 DataSourceConnectionInfoFactory connectionInfoFactory,
                                 SecretCryptoService secretCryptoService,
                                 @Nullable DataSourceEndpointValidator endpointValidator) {
        this.pluginRegistry = pluginRegistry;
        this.poolManager = poolManager;
        this.connectionInfoFactory = connectionInfoFactory;
        this.secretCryptoService = secretCryptoService;
        this.endpointValidator = endpointValidator;
    }

    DataSourceServiceImpl(DataSourcePluginRegistry pluginRegistry,
                          DataSourceConnectionPoolManager poolManager,
                          DataSourceConnectionInfoFactory connectionInfoFactory,
                          SecretCryptoService secretCryptoService) {
        this(pluginRegistry, poolManager, connectionInfoFactory, secretCryptoService, null);
    }

    @Override
    public boolean save(DataSource entity) {
        if (entity == null) {
            return false;
        }
        DataSource toPersist = copyForPersistenceWithEncryptedPassword(entity);
        boolean saved = super.save(toPersist);
        if (toPersist.getId() != null) {
            entity.setId(toPersist.getId());
        }
        if (toPersist.getCreatedAt() != null) {
            entity.setCreatedAt(toPersist.getCreatedAt());
        }
        if (toPersist.getUpdatedAt() != null) {
            entity.setUpdatedAt(toPersist.getUpdatedAt());
        }
        return saved;
    }

    @Override
    public boolean updateById(DataSource entity) {
        if (entity == null) {
            return false;
        }
        return super.updateById(copyForPersistenceWithEncryptedPassword(entity));
    }

    @Override
    public DataSource getById(Serializable id) {
        return decryptEntity(super.getById(id));
    }

    @Override
    public DataSource getOne(Wrapper<DataSource> queryWrapper, boolean throwEx) {
        return decryptEntity(super.getOne(queryWrapper, throwEx));
    }

    @Override
    public List<DataSource> list(Wrapper<DataSource> queryWrapper) {
        return decryptEntities(super.list(queryWrapper));
    }

    @Override
    public List<DataSource> listByIds(Collection<? extends Serializable> idList) {
        return decryptEntities(super.listByIds(idList));
    }

    @Override
    public IPage<DataSource> getDataSourcePage(DataSourceSearchQuery query) {
        Page<DataSource> page = new Page<>(query.getPage(), query.getSize());
        IPage<DataSource> result = this.baseMapper.selectDataSourceList(page, query);
        if (result != null && result.getRecords() != null) {
            result.getRecords().forEach(this::decryptEntity);
        }
        return result;
    }

    @Override
    @Transactional
    public void updateStatus(Long id, String status) {
        DataSource ds = new DataSource();
        ds.setId(id);
        ds.setStatus(status);
        this.updateById(ds);
        poolManager.invalidate(id);
    }

    @Override
    public ConnectionTestResult testConnection(TestConnectionRequest request) {
        if (request.getType() == null || request.getType().isBlank()) {
            return ConnectionTestResult.failure("请选择数据源类型");
        }
        if (endpointValidator != null) {
            endpointValidator.validate(request.getHost(), request.getPort(), request.getConnectionParams());
        }

        DataSource probe = new DataSource();
        probe.setType(request.getType());
        probe.setHost(request.getHost());
        probe.setPort(request.getPort());
        probe.setDatabaseName(request.getDatabaseName());
        probe.setUsername(request.getUsername());
        probe.setPassword(request.getPassword());
        probe.setConnectionParams(request.getConnectionParams());

        return pluginRegistry.getPlugin(request.getType())
                .map(plugin -> plugin.testConnectionDetailed(connectionInfoFactory.bypassingPool(probe)))
                .orElseGet(() -> ConnectionTestResult.failure("暂不支持的数据源类型: " + request.getType()));
    }

    @Override
    public ConnectionTestResult testConnection(Long id) {
        DataSource ds = this.getById(id);
        if (ds == null) {
            return ConnectionTestResult.failure("数据源不存在或已删除");
        }
        if (endpointValidator != null) {
            endpointValidator.validate(ds.getHost(), ds.getPort(), ds.getConnectionParams());
        }
        return pluginRegistry.getPlugin(ds.getType())
                .map(plugin -> plugin.testConnectionDetailed(connectionInfoFactory.bypassingPool(ds)))
                .orElseGet(() -> ConnectionTestResult.failure("暂不支持的数据源类型: " + ds.getType()));
    }

    @Override
    public Map<Long, Long> countByOwner(Long groupId) {
        List<DataSourceMapper.OwnerCountRow> rows = this.baseMapper.countByOwnerUserId(groupId);
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (rows != null) {
            for (DataSourceMapper.OwnerCountRow row : rows) {
                if (row.ownerUserId() != null && row.cnt() != null) {
                    counts.put(row.ownerUserId(), row.cnt());
                }
            }
        }
        return counts;
    }

    @Override
    public long countByGroupAndOwner(Long groupId, Long ownerUserId) {
        if (groupId == null || ownerUserId == null) {
            return 0L;
        }
        return this.baseMapper.countByGroupAndOwnerUserId(groupId, ownerUserId);
    }

    @Override
    public Map<Long, Long> countByOwnerAcrossGroups(Long ownerUserId) {
        if (ownerUserId == null) {
            return Map.of();
        }
        List<DataSourceMapper.GroupCountRow> rows = this.baseMapper.countByOwnerAcrossGroups(ownerUserId);
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (rows != null) {
            for (DataSourceMapper.GroupCountRow row : rows) {
                if (row.groupId() != null && row.cnt() != null && row.cnt() > 0) {
                    counts.put(row.groupId(), row.cnt());
                }
            }
        }
        return counts;
    }

    @Override
    @Transactional
    public int transferOwner(
            Long groupId,
            List<Long> ids,
            Long fromOwnerUserId,
            Long targetOwnerUserId,
            String targetOwnerName,
            Long operatorUserId) {
        List<Long> distinctIds = ids == null
                ? List.of()
                : ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty() && fromOwnerUserId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择要转移的数据源或指定原负责人");
        }

        if (!distinctIds.isEmpty()) {
            List<DataSource> matched = super.list(new LambdaQueryWrapper<DataSource>()
                    .eq(DataSource::getGroupId, groupId)
                    .in(DataSource::getId, distinctIds));
            if (matched.size() != distinctIds.size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "包含不存在或不属于当前项目组的数据源");
            }
            UpdateWrapper<DataSource> update = new UpdateWrapper<DataSource>()
                    .eq("group_id", groupId)
                    .in("id", distinctIds)
                    .set("owner_user_id", targetOwnerUserId)
                    .set("owner", targetOwnerName)
                    .set("updated_by", operatorUserId);
            return this.baseMapper.update(null, update);
        }

        UpdateWrapper<DataSource> update = new UpdateWrapper<DataSource>()
                .eq("group_id", groupId)
                .eq("owner_user_id", fromOwnerUserId)
                .set("owner_user_id", targetOwnerUserId)
                .set("owner", targetOwnerName)
                .set("updated_by", operatorUserId);
        return this.baseMapper.update(null, update);
    }

    private DataSource copyForPersistenceWithEncryptedPassword(DataSource source) {
        DataSource copy = copyForPersistence(source);
        String password = source.getPassword();
        if (password != null && !password.isEmpty()) {
            copy.setPassword(secretCryptoService.encrypt(password));
        }
        return copy;
    }

    private static DataSource copyForPersistence(DataSource source) {
        DataSource copy = new DataSource();
        copy.setId(source.getId());
        copy.setGroupId(source.getGroupId());
        copy.setName(source.getName());
        copy.setType(source.getType());
        copy.setDescription(source.getDescription());
        copy.setHost(source.getHost());
        copy.setPort(source.getPort());
        copy.setDatabaseName(source.getDatabaseName());
        copy.setUsername(source.getUsername());
        copy.setPassword(source.getPassword());
        copy.setConnectionParams(source.getConnectionParams());
        copy.setStatus(source.getStatus());
        copy.setQueryReadOnly(source.getQueryReadOnly());
        copy.setOwner(source.getOwner());
        copy.setOwnerUserId(source.getOwnerUserId());
        copy.setCreatedBy(source.getCreatedBy());
        copy.setUpdatedBy(source.getUpdatedBy());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        return copy;
    }

    private DataSource decryptEntity(DataSource entity) {
        if (entity != null && entity.getPassword() != null) {
            entity.setPassword(secretCryptoService.decryptOrPlaintext(entity.getPassword()));
        }
        return entity;
    }

    private List<DataSource> decryptEntities(List<DataSource> entities) {
        if (entities != null) {
            entities.forEach(this::decryptEntity);
        }
        return entities;
    }
}
