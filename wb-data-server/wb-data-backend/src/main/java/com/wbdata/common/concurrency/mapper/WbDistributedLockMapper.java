package com.wbdata.common.concurrency.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface WbDistributedLockMapper {

    @Insert("INSERT IGNORE INTO wb_distributed_lock (lock_name, owner_id, locked_until, updated_at) "
            + "VALUES (#{lockName}, #{ownerId}, TIMESTAMPADD(MICROSECOND, #{leaseMicros}, UTC_TIMESTAMP(3)), UTC_TIMESTAMP(3))")
    int insertIfAbsent(@Param("lockName") String lockName,
                       @Param("ownerId") String ownerId,
                       @Param("leaseMicros") long leaseMicros);

    @Update("UPDATE wb_distributed_lock "
            + "SET owner_id = #{ownerId}, "
            + "    locked_until = TIMESTAMPADD(MICROSECOND, #{leaseMicros}, UTC_TIMESTAMP(3)), "
            + "    updated_at = UTC_TIMESTAMP(3) "
            + "WHERE lock_name = #{lockName} AND locked_until <= UTC_TIMESTAMP(3)")
    int takeoverIfExpired(@Param("lockName") String lockName,
                          @Param("ownerId") String ownerId,
                          @Param("leaseMicros") long leaseMicros);

    @Update("UPDATE wb_distributed_lock "
            + "SET locked_until = TIMESTAMPADD(MICROSECOND, #{leaseMicros}, UTC_TIMESTAMP(3)), "
            + "    updated_at = UTC_TIMESTAMP(3) "
            + "WHERE lock_name = #{lockName} AND owner_id = #{ownerId}")
    int updateLeaseFromNowByOwner(@Param("lockName") String lockName,
                                  @Param("ownerId") String ownerId,
                                  @Param("leaseMicros") long leaseMicros);

    @Delete("DELETE FROM wb_distributed_lock WHERE lock_name = #{lockName} AND owner_id = #{ownerId}")
    int deleteByOwner(@Param("lockName") String lockName, @Param("ownerId") String ownerId);
}
