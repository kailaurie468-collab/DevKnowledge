package com.devknowledge.model;

import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PostgreSQL 自定义 TypeHandler 单元测试")
class PgTypeHandlerTest {

    // 供反射读取泛型 Field 的测试载体
    @SuppressWarnings("unused")
    private static class JsonHolder {
        List<Object> steps;
        Map<String, Object> metadata;
    }

    @Nested
    @DisplayName("UuidArrayTypeHandler")
    class UuidArrayHandlerTests {

        private final UuidArrayTypeHandler handler = new UuidArrayTypeHandler();

        @Test
        @DisplayName("写入正常 UUID[] 调用 conn.createArrayOf(\"uuid\", ...)")
        void writeNormalUuidArray() throws Exception {
            PreparedStatement ps = mock(PreparedStatement.class);
            Connection conn = mock(Connection.class);
            Array pgArray = mock(Array.class);
            UUID[] input = {UUID.randomUUID(), UUID.randomUUID()};

            when(ps.getConnection()).thenReturn(conn);
            when(conn.createArrayOf("uuid", input)).thenReturn(pgArray);

            handler.setParameter(ps, 1, input, JdbcType.ARRAY);

            verify(conn).createArrayOf("uuid", input);
            verify(ps).setArray(1, pgArray);
        }

        @Test
        @DisplayName("写入空 UUID[] 正常创建空 uuid 数组")
        void writeEmptyUuidArray() throws Exception {
            PreparedStatement ps = mock(PreparedStatement.class);
            Connection conn = mock(Connection.class);
            Array pgArray = mock(Array.class);
            UUID[] empty = new UUID[0];

            when(ps.getConnection()).thenReturn(conn);
            when(conn.createArrayOf("uuid", empty)).thenReturn(pgArray);

            handler.setParameter(ps, 2, empty, JdbcType.ARRAY);

            verify(conn).createArrayOf("uuid", empty);
            verify(ps).setArray(2, pgArray);
        }

        @Test
        @DisplayName("写入 null 时安全调用 setNull（含 jdbcType 为 null 场景）")
        void writeNullUuidArray() throws Exception {
            PreparedStatement ps = mock(PreparedStatement.class);

            handler.setParameter(ps, 1, null, JdbcType.ARRAY);
            handler.setParameter(ps, 2, null, null);

            verify(ps).setNull(1, Types.ARRAY);
            verify(ps).setNull(2, Types.ARRAY);
        }

        @Test
        @DisplayName("读取 UUID[]、String Object[]、空数组与 null 均正常转换")
        void readUuidArrays() throws Exception {
            UUID id1 = UUID.randomUUID();
            UUID id2 = UUID.randomUUID();

            Array directArray = mock(Array.class);
            when(directArray.getArray()).thenReturn(new UUID[]{id1, id2});

            Array stringObjArray = mock(Array.class);
            when(stringObjArray.getArray()).thenReturn(new Object[]{id1.toString(), null, id2});

            Array emptyArray = mock(Array.class);
            when(emptyArray.getArray()).thenReturn(new Object[0]);

            Array nullInnerArray = mock(Array.class);
            when(nullInnerArray.getArray()).thenReturn(null);

            ResultSet rs = mock(ResultSet.class);
            when(rs.getArray("doc_ids")).thenReturn(directArray);
            when(rs.getArray(2)).thenReturn(stringObjArray);
            when(rs.getArray(3)).thenReturn(emptyArray);
            when(rs.getArray(4)).thenReturn(null);
            when(rs.getArray(5)).thenReturn(nullInnerArray);

            CallableStatement cs = mock(CallableStatement.class);
            when(cs.getArray(1)).thenReturn(directArray);

            assertThat(handler.getNullableResult(rs, "doc_ids")).containsExactly(id1, id2);
            assertThat(handler.getNullableResult(rs, 2)).containsExactly(id1, null, id2);
            assertThat(handler.getNullableResult(rs, 3)).isEmpty();
            assertThat(handler.getNullableResult(rs, 4)).isEmpty();
            assertThat(handler.getNullableResult(rs, 5)).isEmpty();
            assertThat(handler.getNullableResult(cs, 1)).containsExactly(id1, id2);
        }

        @Test
        @DisplayName("读取非法元素类型时抛出 IllegalArgumentException")
        void readInvalidElementThrows() throws Exception {
            Array badArray = mock(Array.class);
            when(badArray.getArray()).thenReturn(new Object[]{12345});

            ResultSet rs = mock(ResultSet.class);
            when(rs.getArray("doc_ids")).thenReturn(badArray);

            assertThatThrownBy(() -> handler.getNullableResult(rs, "doc_ids"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("PgJsonbTypeHandler")
    class PgJsonbHandlerTests {

        @Test
        @DisplayName("写入 Map / List / 原始 JSON String / 普通 String 均包装为 PGobject(jsonb)")
        void writeJsonbValues() throws Exception {
            PgJsonbTypeHandler handler = new PgJsonbTypeHandler();
            PreparedStatement ps = mock(PreparedStatement.class);

            handler.setParameter(ps, 1, Map.of("key", "value", "count", 2), JdbcType.OTHER);
            handler.setParameter(ps, 2, List.of(Map.of("title", "step1")), JdbcType.OTHER);
            handler.setParameter(ps, 3, "{\"raw\":true}", JdbcType.OTHER);
            handler.setParameter(ps, 4, "plain text", JdbcType.OTHER);

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(ps).setObject(org.mockito.ArgumentMatchers.eq(1), captor.capture());
            Object pg1 = captor.getValue();
            assertThat(pg1.getClass().getName()).isEqualTo("org.postgresql.util.PGobject");
            assertThat(readPgType(pg1)).isEqualTo("jsonb");
            assertThat(readPgValue(pg1)).contains("\"key\":\"value\"").contains("\"count\":2");

            ArgumentCaptor<Object> captor2 = ArgumentCaptor.forClass(Object.class);
            verify(ps).setObject(org.mockito.ArgumentMatchers.eq(2), captor2.capture());
            assertThat(readPgType(captor2.getValue())).isEqualTo("jsonb");
            assertThat(readPgValue(captor2.getValue())).isEqualTo("[{\"title\":\"step1\"}]");

            ArgumentCaptor<Object> captor3 = ArgumentCaptor.forClass(Object.class);
            verify(ps).setObject(org.mockito.ArgumentMatchers.eq(3), captor3.capture());
            assertThat(readPgType(captor3.getValue())).isEqualTo("jsonb");
            assertThat(readPgValue(captor3.getValue())).isEqualTo("{\"raw\":true}");

            ArgumentCaptor<Object> captor4 = ArgumentCaptor.forClass(Object.class);
            verify(ps).setObject(org.mockito.ArgumentMatchers.eq(4), captor4.capture());
            assertThat(readPgType(captor4.getValue())).isEqualTo("jsonb");
            assertThat(readPgValue(captor4.getValue())).isEqualTo("\"plain text\"");
        }

        @Test
        @DisplayName("写入 null 时安全调用 setNull（含 jdbcType 为 null 场景）")
        void writeNullJsonb() throws Exception {
            PgJsonbTypeHandler handler = new PgJsonbTypeHandler();
            PreparedStatement ps = mock(PreparedStatement.class);

            handler.setParameter(ps, 1, null, JdbcType.OTHER);
            handler.setParameter(ps, 2, null, null);

            verify(ps).setNull(1, Types.OTHER);
            verify(ps).setNull(2, Types.OTHER);
        }

        @Test
        @DisplayName("从 PGobject 与 String 双向安全读取 Map / List / String / null")
        @SuppressWarnings("unchecked")
        void readJsonbValues() throws Exception {
            Field stepsField = JsonHolder.class.getDeclaredField("steps");
            Field metadataField = JsonHolder.class.getDeclaredField("metadata");

            PgJsonbTypeHandler listHandler = new PgJsonbTypeHandler(List.class, stepsField);
            PgJsonbTypeHandler mapHandler = new PgJsonbTypeHandler(Map.class, metadataField);
            PgJsonbTypeHandler stringHandler = new PgJsonbTypeHandler(String.class);

            Object listPg = newPgObject("jsonb", "[{\"title\":\"step1\"},{\"title\":\"step2\"}]");
            Object emptyListPg = newPgObject("jsonb", "[]");
            Object mapPg = newPgObject("jsonb", "{\"source\":\"demo\",\"count\":3}");

            ResultSet rs = mock(ResultSet.class);
            when(rs.getObject("suggested_steps")).thenReturn(listPg);
            when(rs.getObject(2)).thenReturn(emptyListPg);
            when(rs.getObject("metadata")).thenReturn(mapPg);
            when(rs.getObject(3)).thenReturn("{\"a\":1}");
            when(rs.getObject(4)).thenReturn(null);
            when(rs.getObject(5)).thenReturn("   ");
            when(rs.getObject(6)).thenReturn("null");

            CallableStatement cs = mock(CallableStatement.class);
            when(cs.getObject(1)).thenReturn(mapPg);

            List<Object> steps = (List<Object>) listHandler.getNullableResult(rs, "suggested_steps");
            assertThat(steps).hasSize(2);
            assertThat((Map<String, Object>) steps.get(0)).containsEntry("title", "step1");
            assertThat((List<Object>) listHandler.getNullableResult(rs, 2)).isEmpty();

            Map<String, Object> metadata = (Map<String, Object>) mapHandler.getNullableResult(rs, "metadata");
            assertThat(metadata).containsEntry("source", "demo").containsEntry("count", 3);
            assertThat((Map<String, Object>) mapHandler.getNullableResult(cs, 1))
                    .containsEntry("source", "demo");

            assertThat(stringHandler.getNullableResult(rs, 3)).isEqualTo("{\"a\":1}");
            assertThat(mapHandler.getNullableResult(rs, 4)).isNull();
            assertThat(mapHandler.getNullableResult(rs, 5)).isNull();
            assertThat(mapHandler.getNullableResult(rs, 6)).isNull();
        }
    }

    private static Object newPgObject(String type, String value) throws Exception {
        Class<?> clazz = Class.forName("org.postgresql.util.PGobject");
        Constructor<?> ctor = clazz.getDeclaredConstructor();
        Object instance = ctor.newInstance();
        clazz.getMethod("setType", String.class).invoke(instance, type);
        clazz.getMethod("setValue", String.class).invoke(instance, value);
        return instance;
    }

    private static String readPgType(Object pgObject) throws Exception {
        Method method = pgObject.getClass().getMethod("getType");
        return (String) method.invoke(pgObject);
    }

    private static String readPgValue(Object pgObject) throws Exception {
        Method method = pgObject.getClass().getMethod("getValue");
        return (String) method.invoke(pgObject);
    }
}
