package com.devknowledge.model;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;

import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.UUID;

/**
 * PostgreSQL uuid[] 与 Java UUID[] 类型转换器。
 * 写入时显式创建 uuid 数组避免 text[] 类型不匹配；读取时兼容 UUID[]、Object[] 与空数组。
 */
@MappedTypes(UUID[].class)
@MappedJdbcTypes(JdbcType.ARRAY)
public class UuidArrayTypeHandler extends BaseTypeHandler<UUID[]> {

    @Override
    public void setParameter(PreparedStatement ps, int i, UUID[] parameter, JdbcType jdbcType) throws SQLException {
        if (parameter == null) {
            ps.setNull(i, jdbcType != null ? jdbcType.TYPE_CODE : Types.ARRAY);
            return;
        }
        setNonNullParameter(ps, i, parameter, jdbcType);
    }

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, UUID[] parameter, JdbcType jdbcType) throws SQLException {
        Connection conn = ps.getConnection();
        Array array = conn.createArrayOf("uuid", parameter);
        ps.setArray(i, array);
    }

    @Override
    public UUID[] getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return toUuidArray(rs.getArray(columnName));
    }

    @Override
    public UUID[] getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return toUuidArray(rs.getArray(columnIndex));
    }

    @Override
    public UUID[] getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return toUuidArray(cs.getArray(columnIndex));
    }

    private UUID[] toUuidArray(Array array) throws SQLException {
        if (array == null) {
            return new UUID[0];
        }
        try {
            Object raw = array.getArray();
            if (raw == null) {
                return new UUID[0];
            }
            if (raw instanceof UUID[] uuids) {
                return uuids;
            }
            if (raw instanceof Object[] elements) {
                UUID[] result = new UUID[elements.length];
                for (int i = 0; i < elements.length; i++) {
                    Object element = elements[i];
                    if (element == null) {
                        result[i] = null;
                    } else if (element instanceof UUID uuid) {
                        result[i] = uuid;
                    } else if (element instanceof String s) {
                        result[i] = UUID.fromString(s);
                    } else {
                        throw new IllegalArgumentException("无法将数组元素转换为 UUID: " + element.getClass());
                    }
                }
                return result;
            }
            throw new IllegalArgumentException("无法将 JDBC 数组转换为 UUID[]: " + raw.getClass());
        } finally {
            try {
                array.free();
            } catch (Exception ignored) {
                // 部分 mock 或驱动实现不支持 free，忽略释放异常
            }
        }
    }
}
