package com.wbdata.offline.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wbdata.offline.entity.WbOfflineFolderIndex;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface WbOfflineFolderIndexMapper extends BaseMapper<WbOfflineFolderIndex> {

    @Select("""
            SELECT id, group_id, branch, folder_path, parent_dir, name
            FROM wb_offline_folder_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            """)
    List<WbOfflineFolderIndex> findByGroupAndBranch(@Param("groupId") Long groupId,
                                                    @Param("branch") String branch);

    @Select("""
            SELECT id, group_id, branch, folder_path, parent_dir, name
            FROM wb_offline_folder_index
            WHERE group_id = #{groupId} AND branch = #{branch} AND parent_dir = #{parentDir}
            ORDER BY name ASC
            """)
    List<WbOfflineFolderIndex> findByGroupAndBranchAndParentDir(@Param("groupId") Long groupId,
                                                                @Param("branch") String branch,
                                                                @Param("parentDir") String parentDir);

    @Select("""
            <script>
            SELECT DISTINCT parent_dir
            FROM wb_offline_folder_index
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
            SELECT id, group_id, branch, folder_path, parent_dir, name
            FROM wb_offline_folder_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            <if test="keywordLike != null and keywordLike != ''">
              AND (LOWER(name) LIKE #{keywordLike} ESCAPE '\\\\'
                   OR LOWER(folder_path) LIKE #{keywordLike} ESCAPE '\\\\')
            </if>
            ORDER BY folder_path ASC
            LIMIT #{limit}
            </script>
            """)
    List<WbOfflineFolderIndex> searchByKeyword(@Param("groupId") Long groupId,
                                               @Param("branch") String branch,
                                               @Param("keywordLike") String keywordLike,
                                               @Param("limit") int limit);

    @Select("""
            SELECT id, group_id, branch, folder_path, parent_dir, name
            FROM wb_offline_folder_index
            WHERE group_id = #{groupId} AND branch = #{branch}
              AND folder_path LIKE #{prefixLike} ESCAPE '\\\\'
            """)
    List<WbOfflineFolderIndex> findByGroupAndBranchAndPathPrefixLike(@Param("groupId") Long groupId,
                                                                     @Param("branch") String branch,
                                                                     @Param("prefixLike") String prefixLike);

    @Insert("""
            <script>
            INSERT IGNORE INTO wb_offline_folder_index
                (group_id, branch, folder_path, parent_dir, name)
            VALUES
            <foreach collection="items" item="item" separator=",">
                (#{item.groupId}, #{item.branch}, #{item.folderPath}, #{item.parentDir}, #{item.name})
            </foreach>
            </script>
            """)
    int insertBatchIgnore(@Param("items") List<WbOfflineFolderIndex> items);

    @Delete("""
            <script>
            DELETE FROM wb_offline_folder_index
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
            </script>
            """)
    int deleteByIds(@Param("ids") List<Long> ids);

    @Delete("""
            DELETE FROM wb_offline_folder_index
            WHERE group_id = #{groupId} AND branch = #{branch}
            """)
    int deleteByGroupAndBranch(@Param("groupId") Long groupId,
                               @Param("branch") String branch);

    @Delete("""
            DELETE FROM wb_offline_folder_index
            WHERE group_id = #{groupId} AND branch = #{branch}
              AND (folder_path = #{exactPath} OR folder_path LIKE #{prefixLike} ESCAPE '\\\\')
            """)
    int deleteByGroupAndBranchAndPathPrefixLike(@Param("groupId") Long groupId,
                                                 @Param("branch") String branch,
                                                 @Param("exactPath") String exactPath,
                                                 @Param("prefixLike") String prefixLike);
}
