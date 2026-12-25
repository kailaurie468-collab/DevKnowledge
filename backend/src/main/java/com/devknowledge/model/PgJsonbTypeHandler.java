package com.devknowledge.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;

/**
 * PostgreSQL jsonb 安全读写类型转换器。
 * <p>
 * 由于 postgresql 驱动在 pom.xml 中为 runtime 作用域，此处通过反射构造 org.postgresql.util.PGobject
 * 并设置 type="jsonb"，避免编译期强耦合同时确保运行期写入真实 jsonb 类型（兼容 String / Map / List 等）。
 */
@MappedJdbcTypes(JdbcType.OTHER)
public class PgJsonbTypeHandler extends BaseTypeHandler<Object> {

    private static final String PG_OBJECT_CLASS_NAME = "org.postgresql.util.PGobject";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().findAndRegisterModules();

    private static volatile PgObjectMeta pgObjectMeta;

    private final Class<?> type;
    private final Field field;

    public PgJsonbTypeHandler() {
        this(Object.class, null);
    }

    public PgJsonbTypeHandler(Class<?> type) {
        this(type, null);
    }

    public PgJsonbTypeHandler(Class<?> type, Field field) {
        this.type = type != null ? type : Object.class;
        this.field = field;
    }

    @Override
    public void setParameter(PreparedStatement ps, int i, Object parameter, JdbcType jdbcType) throws SQLException {
        if (parameter == null) {
            ps.setNull(i, jdbcType != null ? jdbcType.TYPE_CODE : Types.OTHER);
            return;
        }
        setNonNullParameter(ps, i, parameter, jdbcType);
    }

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, Object parameter, JdbcType jdbcType) throws SQLException {
        String json = toJsonString(parameter);
        Object pgObject = createPgJsonbObject(json);
        ps.setObject(i, pgObject);
    }

    @Override
    public Object getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parseJsonObject(rs.getObject(columnName));
    }

    @Override
    public Object getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parseJsonObject(rs.getObject(columnIndex));
    }

    @Override
    public Object getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parseJsonObject(cs.getObject(columnIndex));
    }

    private String toJsonString(Object parameter) throws SQLException {
        if (parameter instanceof String str) {
            if (looksLikeValidJson(str)) {
                return str;
            }
            try {
                return OBJECT_MAPPER.writeValueAsString(str);
            } catch (JsonProcessingException e) {
                throw new SQLException("JSONB 字符串序列化失败", e);
            }
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(parameter);
        } catch (JsonProcessingException e) {
            throw new SQLException("JSONB 对象序列化失败: " + parameter.getClass().getName(), e);
        }
    }

    private boolean looksLikeValidJson(String str) {
        String trimmed = str.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        char first = trimmed.charAt(0);
        boolean jsonStart = first == '{' || first == '[' || first == '"'
                || first == 't' || first == 'f' || first == 'n'
                || first == '-' || Character.isDigit(first);
        if (!jsonStart) {
            return false;
        }
        try {
            OBJECT_MAPPER.readTree(trimmed);
            return true;
        } catch (JsonProcessingException ignored) {
            return false;
        }
    }

    private Object parseJsonObject(Object raw) throws SQLException {
        if (raw == null) {
            return null;
        }
        String json = extractJsonText(raw);
        if (json == null || json.isBlank()) {
            return null;
        }
        if (type == String.class) {
            return json;
        }
        try {
            JavaType targetType = field != null
                    ? OBJECT_MAPPER.getTypeFactory().constructType(field.getGenericType())
                    : OBJECT_MAPPER.getTypeFactory().constructType(type);
            return OBJECT_MAPPER.readValue(json, targetType);
        } catch (JsonProcessingException e) {
            throw new SQLException("JSONB 反序列化失败: targetType=" + type.getName(), e);
        }
    }

    private String extractJsonText(Object raw) throws SQLException {
        if (raw instanceof String s) {
            return s;
        }
        if (PG_OBJECT_CLASS_NAME.equals(raw.getClass().getName())) {
            try {
                Method getValue = getPgObjectMeta().getValueMethod();
                Object value = getValue.invoke(raw);
                return value != null ? value.toString() : null;
            } catch (IllegalAccessException | InvocationTargetException e) {
                throw new SQLException("读取 PostgreSQL PGobject(jsonb) 值失败", e);
            }
        }
        return raw.toString();
    }

    private static Object createPgJsonbObject(String json) throws SQLException {
        PgObjectMeta meta = getPgObjectMeta();
        try {
            Object pgObject = meta.constructor().newInstance();
            meta.setTypeMethod().invoke(pgObject, "jsonb");
            meta.setValueMethod().invoke(pgObject, json);
            return pgObject;
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof SQLException sqlEx) {
                throw sqlEx;
            }
            throw new SQLException("设置 PostgreSQL PGobject(jsonb) 值失败", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new SQLException("无法构造 PostgreSQL PGobject(jsonb)", e);
        }
    }

    private static PgObjectMeta getPgObjectMeta() throws SQLException {
        PgObjectMeta local = pgObjectMeta;
        if (local != null) {
            return local;
        }
        synchronized (PgJsonbTypeHandler.class) {
            if (pgObjectMeta == null) {
                try {
                    Class<?> clazz = Class.forName(PG_OBJECT_CLASS_NAME);
                    Constructor<?> ctor = clazz.getDeclaredConstructor();
                    Method setType = clazz.getMethod("setType", String.class);
                    Method setValue = clazz.getMethod("setValue", String.class);
                    Method getValue = clazz.getMethod("getValue");
                    pgObjectMeta = new PgObjectMeta(ctor, setType, setValue, getValue);
                } catch (ReflectiveOperationException e) {
                    throw new SQLException("当前运行环境缺少 org.postgresql.util.PGobject", e);
                }
            }
            return pgObjectMeta;
        }
    }

    private record PgObjectMeta(
            Constructor<?> constructor,
            Method setTypeMethod,
            Method setValueMethod,
            Method getValueMethod) {
    }
}
