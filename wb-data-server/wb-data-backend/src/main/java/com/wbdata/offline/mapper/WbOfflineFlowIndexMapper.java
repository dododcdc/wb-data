package com.wbdata.offline.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.offline.entity.WbOfflineFlowIndex;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface WbOfflineFlowIndexMapper extends BaseMapper<WbOfflineFlowIndex> {

    record GroupBranchRef(Long groupId, String branch) {
    }

    record OwnerFlowCount(Long ownerUserId, Long flowCount) {
    }

    record GroupBranchStats(Long totalFlows, Long scheduledFlows) {
    }

    record ScheduleDistRow(
            String parseStatus,
            Boolean hasSchedule,
            Boolean scheduleEnabled,
            String schedulePeriod,
            String scheduleCron,
            Long cnt
    ) {
    }

    static String escapeLikeValue(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId}
            """)
    List<WbOfflineFlowIndex> findByGroup(@Param("groupId") Long groupId);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            """)
    List<WbOfflineFlowIndex> findByGroupAndBranch(@Param("groupId") Long groupId,
                                                  @Param("branch") String branch);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND parent_dir = #{parentDir}
            ORDER BY flow_id ASC, flow_path ASC
            """)
    List<WbOfflineFlowIndex> findByGroupAndBranchAndParentDir(@Param("groupId") Long groupId,
                                                              @Param("branch") String branch,
                                                              @Param("parentDir") String parentDir);

    @Select("""
            <script>
            SELECT DISTINCT parent_dir
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND parent_dir IN
            <foreach collection="parentDirs" item="dir" open="(" separator="," close=")">
                #{dir}
            </foreach>
            </script>
            """)
    List<String> findNonEmptyParentDirs(@Param("groupId") Long groupId,
                                        @Param("branch") String branch,
                                        @Param("parentDirs") List<String> parentDirs);

    @Select("""
            <script>
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND flow_path IN
            <foreach collection="paths" item="p" open="(" separator="," close=")">
                #{p}
            </foreach>
            </script>
            """)
    List<WbOfflineFlowIndex> findByGroupAndBranchAndPaths(@Param("groupId") Long groupId,
                                                          @Param("branch") String branch,
                                                          @Param("paths") List<String> paths);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND flow_path = #{flowPath}
            """)
    WbOfflineFlowIndex findByGroupAndPath(@Param("groupId") Long groupId,
                                          @Param("flowPath") String flowPath);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND flow_path = #{flowPath}
            """)
    WbOfflineFlowIndex findByGroupAndBranchAndPath(@Param("groupId") Long groupId,
                                                   @Param("branch") String branch,
                                                   @Param("flowPath") String flowPath);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND flow_id = #{flowId}
            """)
    List<WbOfflineFlowIndex> findByGroupAndFlowId(@Param("groupId") Long groupId,
                                                  @Param("flowId") String flowId);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND flow_id = #{flowId}
            """)
    List<WbOfflineFlowIndex> findByGroupAndBranchAndFlowId(@Param("groupId") Long groupId,
                                                           @Param("branch") String branch,
                                                           @Param("flowId") String flowId);

    @Select("""
            <script>
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id IN
            <foreach collection="groupIds" item="gid" open="(" separator="," close=")">
                #{gid}
            </foreach>
            </script>
            """)
    List<WbOfflineFlowIndex> findByGroupIds(@Param("groupIds") List<Long> groupIds);

    @Select("""
            <script>
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND flow_id IN
            <foreach collection="flowIds" item="fid" open="(" separator="," close=")">
                #{fid}
            </foreach>
            </script>
            """)
    List<WbOfflineFlowIndex> findByGroupAndFlowIds(@Param("groupId") Long groupId,
                                                   @Param("flowIds") List<String> flowIds);

    @Select("""
            <script>
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND flow_id IN
            <foreach collection="flowIds" item="fid" open="(" separator="," close=")">
                #{fid}
            </foreach>
            </script>
            """)
    List<WbOfflineFlowIndex> findByGroupAndBranchAndFlowIds(@Param("groupId") Long groupId,
                                                            @Param("branch") String branch,
                                                            @Param("flowIds") List<String> flowIds);

    @Select("""
            <script>
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
            </script>
            """)
    List<WbOfflineFlowIndex> findByIds(@Param("ids") List<Long> ids);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND flow_path LIKE #{prefixLike} ESCAPE '\\\\'
            """)
    List<WbOfflineFlowIndex> findByGroupAndPathPrefixLike(@Param("groupId") Long groupId,
                                                          @Param("prefixLike") String prefixLike);

    default List<WbOfflineFlowIndex> findByGroupAndPathPrefix(Long groupId, String prefix) {
        return findByGroupAndPathPrefixLike(groupId, escapeLikeValue(prefix) + "%");
    }

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND flow_path LIKE #{prefixLike} ESCAPE '\\\\'
            """)
    List<WbOfflineFlowIndex> findByGroupAndBranchAndPathPrefixLike(@Param("groupId") Long groupId,
                                                                   @Param("branch") String branch,
                                                                   @Param("prefixLike") String prefixLike);

    default List<WbOfflineFlowIndex> findByGroupAndBranchAndPathPrefix(Long groupId, String branch, String prefix) {
        return findByGroupAndBranchAndPathPrefixLike(groupId, branch, escapeLikeValue(prefix) + "%");
    }

    @Select("""
            <script>
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            <if test="keywordLike != null and keywordLike != ''">
              AND (LOWER(COALESCE(flow_id, '')) LIKE #{keywordLike} ESCAPE '\\\\'
                   OR LOWER(flow_path) LIKE #{keywordLike} ESCAPE '\\\\')
            </if>
            <choose>
              <when test="unassignedOnly">
                AND owner_user_id IS NULL
              </when>
              <when test="ownerUserId != null">
                AND owner_user_id = #{ownerUserId}
              </when>
            </choose>
            ORDER BY flow_path ASC
            LIMIT #{limit}
            </script>
            """)
    List<WbOfflineFlowIndex> searchFlowsForTree(@Param("groupId") Long groupId,
                                                @Param("branch") String branch,
                                                @Param("keywordLike") String keywordLike,
                                                @Param("ownerUserId") Long ownerUserId,
                                                @Param("unassignedOnly") boolean unassignedOnly,
                                                @Param("limit") int limit);

    @Select("""
            <script>
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE parse_status = 'OK'
              AND flow_id IS NOT NULL
              <if test="excludeGroupId != null and excludeFlowId != null">
                AND NOT (group_id = #{excludeGroupId} AND flow_id = #{excludeFlowId})
              </if>
              AND (
                <choose>
                  <when test="(matchedGroupBranches != null and !matchedGroupBranches.isEmpty()) or (keywordGroupBranches != null and !keywordGroupBranches.isEmpty())">
                    <if test="matchedGroupBranches != null and !matchedGroupBranches.isEmpty()">
                      <foreach collection="matchedGroupBranches" item="gb" open="(" separator=" OR " close=")">
                        (group_id = #{gb.groupId} AND branch = #{gb.branch})
                      </foreach>
                    </if>
                    <if test="matchedGroupBranches != null and !matchedGroupBranches.isEmpty() and keywordGroupBranches != null and !keywordGroupBranches.isEmpty()">
                      OR
                    </if>
                    <if test="keywordGroupBranches != null and !keywordGroupBranches.isEmpty()">
                      (
                        <foreach collection="keywordGroupBranches" item="gb" open="(" separator=" OR " close=")">
                          (group_id = #{gb.groupId} AND branch = #{gb.branch})
                        </foreach>
                        <if test="keywordLike != null and keywordLike != ''">
                          AND (LOWER(flow_id) LIKE #{keywordLike} ESCAPE '\\\\'
                               OR LOWER(flow_path) LIKE #{keywordLike} ESCAPE '\\\\')
                        </if>
                      )
                    </if>
                  </when>
                  <otherwise>
                    1 = 0
                  </otherwise>
                </choose>
              )
            ORDER BY
              <if test="orderedGroupIds != null and !orderedGroupIds.isEmpty()">
                CASE group_id
                <foreach collection="orderedGroupIds" item="gid" index="idx">
                  WHEN #{gid} THEN #{idx}
                </foreach>
                ELSE 999999 END,
              </if>
              flow_id ASC
            LIMIT #{limit}
            </script>
            """)
    List<WbOfflineFlowIndex> searchDependencyCandidates(@Param("matchedGroupBranches") List<GroupBranchRef> matchedGroupBranches,
                                                        @Param("keywordGroupBranches") List<GroupBranchRef> keywordGroupBranches,
                                                        @Param("orderedGroupIds") List<Long> orderedGroupIds,
                                                        @Param("keywordLike") String keywordLike,
                                                        @Param("excludeGroupId") Long excludeGroupId,
                                                        @Param("excludeFlowId") String excludeFlowId,
                                                        @Param("limit") int limit);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND owner_user_id = #{ownerUserId}
            """)
    List<WbOfflineFlowIndex> findByGroupAndOwnerUserId(@Param("groupId") Long groupId,
                                                       @Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT id, group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                   has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                   cross_group_dependency, failure_policy, dependency_count,
                   file_mtime_ms, file_size, updated_at
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND owner_user_id = #{ownerUserId}
            """)
    List<WbOfflineFlowIndex> findByGroupAndBranchAndOwnerUserId(@Param("groupId") Long groupId,
                                                                @Param("branch") String branch,
                                                                @Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT owner_user_id AS ownerUserId, COUNT(*) AS flowCount
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND owner_user_id IS NOT NULL
            GROUP BY owner_user_id
            """)
    List<OwnerFlowCount> countByGroupAndBranchGroupByOwner(@Param("groupId") Long groupId,
                                                           @Param("branch") String branch);

    @Select("""
            SELECT COUNT(*) AS totalFlows,
                   COALESCE(SUM(CASE WHEN parse_status = 'OK' AND has_schedule = TRUE AND schedule_enabled = TRUE THEN 1 ELSE 0 END), 0) AS scheduledFlows
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            """)
    GroupBranchStats summarizeGroupBranchStats(@Param("groupId") Long groupId,
                                               @Param("branch") String branch);

    @Select("""
            SELECT parse_status AS parseStatus,
                   has_schedule AS hasSchedule,
                   schedule_enabled AS scheduleEnabled,
                   schedule_period AS schedulePeriod,
                   schedule_cron AS scheduleCron,
                   COUNT(*) AS cnt
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            GROUP BY parse_status, has_schedule, schedule_enabled, schedule_period, schedule_cron
            """)
    List<ScheduleDistRow> summarizeScheduleDistribution(@Param("groupId") Long groupId,
                                                        @Param("branch") String branch);

    @Select("""
            SELECT COUNT(DISTINCT flow_path)
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND owner_user_id = #{ownerUserId}
            """)
    long countByGroupAndOwnerUserId(@Param("groupId") Long groupId,
                                    @Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT group_id AS groupId, COUNT(DISTINCT flow_path) AS cnt
            FROM wb_offline_flow_index
            WHERE owner_user_id = #{ownerUserId}
            GROUP BY group_id
            """)
    List<Map<String, Object>> countByOwnerUserIdGroupByGroup(@Param("ownerUserId") Long ownerUserId);

    @Select("""
            SELECT COUNT(*)
            FROM wb_offline_flow_index
            WHERE parse_status <> 'OK'
            """)
    long countInvalidFlows();

    @Select("""
            SELECT COUNT(*)
            FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND parse_status <> 'OK'
            """)
    long countInvalidFlowsInGroupBranch(@Param("groupId") Long groupId,
                                        @Param("branch") String branch);

    @Select("""
            SELECT COUNT(*)
            FROM (
                SELECT group_id, branch, flow_id
                FROM wb_offline_flow_index
                WHERE parse_status = 'OK' AND flow_id IS NOT NULL
                GROUP BY group_id, branch, flow_id
                HAVING COUNT(*) > 1
            ) dup
            """)
    long countDuplicateFlowIds();

    @Select("""
            SELECT COUNT(*)
            FROM (
                SELECT flow_id
                FROM wb_offline_flow_index
                WHERE group_id = #{groupId} AND branch = #{branch}
                  AND parse_status = 'OK' AND flow_id IS NOT NULL
                GROUP BY flow_id
                HAVING COUNT(*) > 1
            ) dup
            """)
    long countDuplicateFlowIdsInGroupBranch(@Param("groupId") Long groupId,
                                            @Param("branch") String branch);

    @Insert("""
            <script>
            INSERT INTO wb_offline_flow_index
                (group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                 has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                 cross_group_dependency, failure_policy, dependency_count, file_mtime_ms, file_size, updated_at)
            VALUES
            <foreach collection="list" item="item" separator=",">
                (#{item.groupId}, #{item.branch}, #{item.flowPath}, #{item.parentDir}, #{item.flowId},
                 #{item.ownerUserId}, #{item.parseStatus}, #{item.hasSchedule}, #{item.scheduleEnabled},
                 #{item.schedulePeriod}, #{item.scheduleCron}, #{item.scheduleTimezone},
                 #{item.crossGroupDependency}, #{item.failurePolicy}, #{item.dependencyCount},
                 #{item.fileMtimeMs}, #{item.fileSize}, #{item.updatedAt})
            </foreach>
            </script>
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertBatch(List<WbOfflineFlowIndex> items);

    @Insert("""
            <script>
            INSERT INTO wb_offline_flow_index
                (group_id, branch, flow_path, parent_dir, flow_id, owner_user_id, parse_status,
                 has_schedule, schedule_enabled, schedule_period, schedule_cron, schedule_timezone,
                 cross_group_dependency, failure_policy, dependency_count, file_mtime_ms, file_size, updated_at)
            VALUES
            <foreach collection="list" item="item" separator=",">
                (#{item.groupId}, #{item.branch}, #{item.flowPath}, #{item.parentDir}, #{item.flowId},
                 #{item.ownerUserId}, #{item.parseStatus}, #{item.hasSchedule}, #{item.scheduleEnabled},
                 #{item.schedulePeriod}, #{item.scheduleCron}, #{item.scheduleTimezone},
                 #{item.crossGroupDependency}, #{item.failurePolicy}, #{item.dependencyCount},
                 #{item.fileMtimeMs}, #{item.fileSize}, #{item.updatedAt})
            </foreach>
            ON DUPLICATE KEY UPDATE
                parent_dir = VALUES(parent_dir),
                flow_id = VALUES(flow_id),
                owner_user_id = VALUES(owner_user_id),
                parse_status = VALUES(parse_status),
                has_schedule = VALUES(has_schedule),
                schedule_enabled = VALUES(schedule_enabled),
                schedule_period = VALUES(schedule_period),
                schedule_cron = VALUES(schedule_cron),
                schedule_timezone = VALUES(schedule_timezone),
                cross_group_dependency = VALUES(cross_group_dependency),
                failure_policy = VALUES(failure_policy),
                dependency_count = VALUES(dependency_count),
                file_mtime_ms = VALUES(file_mtime_ms),
                file_size = VALUES(file_size),
                updated_at = VALUES(updated_at)
            </script>
            """)
    int upsertBatch(List<WbOfflineFlowIndex> items);

    @Update("""
            UPDATE wb_offline_flow_index
            SET flow_path = CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1)),
                parent_dir = CASE
                    WHEN CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1)) LIKE '_flows/%/%/flow.yaml' THEN
                        LEFT(
                            LEFT(CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1)),
                                 CHAR_LENGTH(CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1))) - 10),
                            CHAR_LENGTH(LEFT(CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1)),
                                             CHAR_LENGTH(CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1))) - 10))
                                - CHAR_LENGTH(SUBSTRING_INDEX(
                                    LEFT(CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1)),
                                         CHAR_LENGTH(CONCAT(#{newPrefix}, SUBSTRING(flow_path, CHAR_LENGTH(#{oldPrefix}) + 1))) - 10),
                                    '/', -1))
                                - 1
                        )
                    ELSE '_flows'
                END,
                updated_at = #{updatedAt}
            WHERE group_id = #{groupId} AND branch = #{branch}
              AND flow_path LIKE #{oldPrefixLike} ESCAPE '\\\\'
            """)
    int batchMoveFolderFlows(@Param("groupId") Long groupId,
                             @Param("branch") String branch,
                             @Param("oldPrefix") String oldPrefix,
                             @Param("oldPrefixLike") String oldPrefixLike,
                             @Param("newPrefix") String newPrefix,
                             @Param("updatedAt") LocalDateTime updatedAt);

    @Update("""
            <script>
            UPDATE wb_offline_flow_index
            SET owner_user_id = #{ownerUserId},
                updated_at = #{updatedAt}
            WHERE group_id = #{groupId} AND branch = #{branch}
              AND flow_path IN
              <foreach collection="flowPaths" item="flowPath" open="(" separator="," close=")">
                  #{flowPath}
              </foreach>
            </script>
            """)
    int batchUpdateOwnerByPaths(@Param("groupId") Long groupId,
                                @Param("branch") String branch,
                                @Param("ownerUserId") Long ownerUserId,
                                @Param("flowPaths") List<String> flowPaths,
                                @Param("updatedAt") LocalDateTime updatedAt);

    @Delete("""
            <script>
            DELETE FROM wb_offline_flow_index
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
            </script>
            """)
    int deleteByIds(@Param("ids") List<Long> ids);

    @Delete("""
            DELETE FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND flow_path = #{flowPath}
            """)
    int deleteByGroupAndPath(@Param("groupId") Long groupId,
                             @Param("flowPath") String flowPath);

    @Delete("""
            DELETE FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND flow_path = #{flowPath}
            """)
    int deleteByGroupAndBranchAndPath(@Param("groupId") Long groupId,
                                      @Param("branch") String branch,
                                      @Param("flowPath") String flowPath);

    @Delete("""
            DELETE FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND flow_path LIKE #{prefixLike} ESCAPE '\\\\'
            """)
    int deleteByGroupAndPathPrefixLike(@Param("groupId") Long groupId,
                                       @Param("prefixLike") String prefixLike);

    default int deleteByGroupAndPathPrefix(Long groupId, String prefix) {
        return deleteByGroupAndPathPrefixLike(groupId, escapeLikeValue(prefix) + "%");
    }

    @Delete("""
            DELETE FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND flow_path LIKE #{prefixLike} ESCAPE '\\\\'
            """)
    int deleteByGroupAndBranchAndPathPrefixLike(@Param("groupId") Long groupId,
                                                @Param("branch") String branch,
                                                @Param("prefixLike") String prefixLike);

    default int deleteByGroupAndBranchAndPathPrefix(Long groupId, String branch, String prefix) {
        return deleteByGroupAndBranchAndPathPrefixLike(groupId, branch, escapeLikeValue(prefix) + "%");
    }

    @Delete("""
            DELETE FROM wb_offline_flow_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            """)
    int deleteByGroupAndBranch(@Param("groupId") Long groupId,
                               @Param("branch") String branch);

    @Delete("""
            DELETE FROM wb_offline_flow_index
            WHERE group_id = #{groupId}
            """)
    int deleteByGroup(@Param("groupId") Long groupId);
}
