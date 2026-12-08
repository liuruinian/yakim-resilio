package com.yakim.middleware.resilio.controlplane.infrastructure;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 管理台用户表访问。返回可空 Map——MyBatis 不支持 Optional 作为返回类型。 */
@Mapper
public interface ConsoleUserMapper {

    @Select("""
            SELECT username, password_hash, roles, enabled
            FROM resilio.console_user
            WHERE username = #{username}
            """)
    Map<String, Object> find(@Param("username") String username);

    @Insert("""
            INSERT INTO resilio.console_user(username, password_hash, roles)
            VALUES (#{username}, #{passwordHash}, #{roles})
            ON CONFLICT (username) DO NOTHING
            """)
    int insertIfAbsent(@Param("username") String username,
                       @Param("passwordHash") String passwordHash,
                       @Param("roles") String roles);

    @Update("""
            UPDATE resilio.console_user
            SET password_hash = #{passwordHash}, roles = #{roles}, updated_at = now()
            WHERE username = #{username}
            """)
    int updateCredentials(@Param("username") String username,
                          @Param("passwordHash") String passwordHash,
                          @Param("roles") String roles);

    @Update("""
            UPDATE resilio.console_user
            SET roles = #{roles}, enabled = #{enabled}, updated_at = now()
            WHERE username = #{username}
            """)
    int updateMeta(@Param("username") String username,
                   @Param("roles") String roles,
                   @Param("enabled") boolean enabled);

    @Select("""
            SELECT username, password_hash, roles, enabled
            FROM resilio.console_user
            ORDER BY username
            """)
    List<Map<String, Object>> listAll();
}
