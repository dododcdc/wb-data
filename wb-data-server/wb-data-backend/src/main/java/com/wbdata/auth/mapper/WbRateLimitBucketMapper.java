package com.wbdata.auth.mapper;

import com.wbdata.auth.entity.WbRateLimitBucket;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface WbRateLimitBucketMapper {

    @Select("SELECT scope, bucket_key, hit_count, window_expires_at, locked_until, updated_at "
            + "FROM wb_rate_limit_bucket WHERE scope = #{scope} AND bucket_key = #{bucketKey}")
    WbRateLimitBucket findOne(@Param("scope") String scope, @Param("bucketKey") String bucketKey);

    @Insert("INSERT IGNORE INTO wb_rate_limit_bucket (scope, bucket_key, hit_count, window_expires_at, locked_until, updated_at) "
            + "VALUES (#{scope}, #{bucketKey}, 0, #{epoch}, NULL, #{now})")
    int insertPlaceholderIfAbsent(@Param("scope") String scope,
                                  @Param("bucketKey") String bucketKey,
                                  @Param("epoch") LocalDateTime epoch,
                                  @Param("now") LocalDateTime now);

    @Select("SELECT scope, bucket_key, hit_count, window_expires_at, locked_until, updated_at "
            + "FROM wb_rate_limit_bucket WHERE scope = #{scope} AND bucket_key = #{bucketKey} FOR UPDATE")
    WbRateLimitBucket findForUpdate(@Param("scope") String scope, @Param("bucketKey") String bucketKey);

    @Update("UPDATE wb_rate_limit_bucket SET hit_count = #{hitCount}, window_expires_at = #{windowExpiresAt}, "
            + "locked_until = #{lockedUntil}, updated_at = #{updatedAt} "
            + "WHERE scope = #{scope} AND bucket_key = #{bucketKey}")
    int updateBucket(WbRateLimitBucket bucket);

    @Delete("DELETE FROM wb_rate_limit_bucket WHERE scope = #{scope} AND bucket_key = #{bucketKey}")
    int deleteOne(@Param("scope") String scope, @Param("bucketKey") String bucketKey);

    @Delete("DELETE FROM wb_rate_limit_bucket WHERE window_expires_at <= #{cutoff} "
            + "AND (locked_until IS NULL OR locked_until <= #{cutoff})")
    int deleteExpired(@Param("cutoff") LocalDateTime cutoff);
}
