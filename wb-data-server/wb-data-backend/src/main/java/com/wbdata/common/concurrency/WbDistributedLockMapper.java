package com.wbdata.common.concurrency;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface WbDistributedLockMapper {

    @Insert("INSERT IGNORE INTO wb_distributed_lock (lock_name, owner_id, locked_until, updated_at) "
            + "VALUES (#{lockName}, #{ownerId}, #{lockedUntil}, #{now})")
    int insertIfAbsent(@Param("lockName") String lockName,
                       @Param("ownerId") String ownerId,
                       @Param("lockedUntil") LocalDateTime lockedUntil,
                       @Param("now") LocalDateTime now);

    @Update("UPDATE wb_distributed_lock SET owner_id = #{ownerId}, locked_until = #{lockedUntil}, updated_at = #{now} "
            + "WHERE lock_name = #{lockName} AND locked_until <= #{now}")
    int takeoverIfExpired(@Param("lockName") String lockName,
                          @Param("ownerId") String ownerId,
                          @Param("lockedUntil") LocalDateTime lockedUntil,
                          @Param("now") LocalDateTime now);

    @Update("UPDATE wb_distributed_lock SET locked_until = #{lockedUntil}, updated_at = #{now} "
            + "WHERE lock_name = #{lockName} AND owner_id = #{ownerId}")
    int updateLeaseByOwner(@Param("lockName") String lockName,
                           @Param("ownerId") String ownerId,
                           @Param("lockedUntil") LocalDateTime lockedUntil,
                           @Param("now") LocalDateTime now);

    @Delete("DELETE FROM wb_distributed_lock WHERE lock_name = #{lockName} AND owner_id = #{ownerId}")
    int deleteByOwner(@Param("lockName") String lockName, @Param("ownerId") String ownerId);
}
