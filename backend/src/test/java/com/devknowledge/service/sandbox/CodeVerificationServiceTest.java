package com.devknowledge.service.sandbox;

import com.devknowledge.config.GlobalExceptionHandler;
import com.devknowledge.controller.DemoController;
import com.devknowledge.dto.CodeVerifyRequest;
import com.devknowledge.dto.CodeVerifyResponse;
import com.devknowledge.dto.GenerateDemoRequest;
import com.devknowledge.mapper.DemoMapper;
import com.devknowledge.mapper.FrameworkMapper;
import com.devknowledge.mapper.RagMetricMapper;
import com.devknowledge.mapper.UserAiConfigMapper;
import com.devknowledge.model.UserAiConfig;
import com.devknowledge.security.IpRateLimiter;
import com.devknowledge.service.AiConfigService;
import com.devknowledge.service.DemoService;
import com.devknowledge.service.JiebaSegmenter;
import com.devknowledge.service.KbService;
import com.devknowledge.service.SkillService;
import com.devknowledge.service.TokenCounterService;
import com.devknowledge.service.WikiRetrievalService;
import com.devknowledge.service.ai.AiChunk;
import com.devknowledge.service.ai.DemoToolProvider;
import com.devknowledge.service.ai.ReActAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("CodeVerificationService & DemoController /api/demos/verify + repairRound 硬限单测")
class CodeVerificationServiceTest {

    private CodeVerificationService service;

    @BeforeEach
    void setUp() {
        service = new CodeVerificationService("");
    }

    @Nested
    @DisplayName("1. Java 17 / Android 静态校验与安全红线")
    class JavaVerificationTests {

        @Test
        @DisplayName("合法 Java 17 代码（record / sealed / switch 表达式 / 文本块）通过校验且注释中禁词不误报")
        void validJava17CodePasses() {
            String code = """
                    package com.example.demo;

                    import java.util.List;

                    // 注意：严禁在生产代码中调用 Runtime.getRuntime().exec("ls") 或 new ProcessBuilder("sh")
                    /*
                     * 块注释中的 javax.annotation.processing.AbstractProcessor 也不应误报
                     */
                    public sealed interface Shape permits Shape.Circle, Shape.Rect {
                        enum Kind { CIRCLE, RECT }
                        record Circle(double radius) implements Shape {}
                        record Rect(double width, double height) implements Shape {}

                        static double area(Shape shape) {
                            if (shape instanceof Circle c) {
                                return Math.PI * c.radius() * c.radius();
                            }
                            if (shape instanceof Rect r) {
                                return r.width() * r.height();
                            }
                            return 0.0;
                        }

                        static String label(Kind kind) {
                            return switch (kind) {
                                case CIRCLE -> "circle";
                                case RECT -> "rect";
                            };
                        }

                        static String describe(List<Shape> shapes) {
                            String header = \"\"\"
                                    Shape Summary
                                    -------------
                                    \"\"\";
                            return header + shapes.size();
                        }
                    }
                    """;

            CodeVerifyResponse resp = service.verify(CodeVerifyRequest.builder()
                    .code(code)
                    .language("java")
                    .build()).block();

            assertThat(resp).isNotNull();
            assertThat(resp.isVerified()).isTrue();
            assertThat(resp.isSkipped()).isFalse();
            assertThat(resp.getLanguage()).isEqualTo("java");
            assertThat(resp.getChecker()).isEqualTo("javac");
            assertThat(resp.getDiagnostics()).isEmpty();
            assertThat(resp.getDurationMs()).isGreaterThanOrEqualTo(0L);
        }

        @Test
        @DisplayName("支持传入含多段 Markdown 的内容并自动提取首个匹配语言的围栏代码块")
        void markdownExtractsFirstMatchingJavaBlock() {
            String markdown = """
                    先执行构建命令：

                    ```bash
                    mvn clean test
                    ```

                    以下是核心 Java 实现：

                    ```java
                    public class Calculator {
                        public int sum(int a, int b) {
                            return a + b;
                        }
                    }
                    ```
                    """;

            CodeVerifyResponse resp = service.verify(CodeVerifyRequest.builder()
                    .code(markdown)
                    .language("java")
                    .build()).block();

            assertThat(resp).isNotNull();
            assertThat(resp.isVerified()).isTrue();
            assertThat(resp.getChecker()).isEqualTo("javac");
            assertThat(resp.getDiagnostics()).isEmpty();
        }

        @Test
        @DisplayName("Java 语法错误被 JavaParser 快速精准拦截并返回行列号")
        void javaSyntaxErrorIsIntercepted() {
            String broken = """
                    public class BrokenSyntax {
                        public int broken() {
                            int x = 1 + ;
                            return x
                        }
                    }
                    """;

            CodeVerifyResponse resp = service.verify(CodeVerifyRequest.builder()
                    .code(broken)
                    .language("java")
                    .build()).block();

            assertThat(resp).isNotNull();
            assertThat(resp.isVerified()).isFalse();
            assertThat(resp.isSkipped()).isFalse();
            assertThat(resp.getChecker()).isEqualTo("javaparser");
            assertThat(resp.getDiagnostics()).isNotEmpty();
            assertThat(resp.getDiagnostics().get(0).getCode()).isEqualTo("SYNTAX_ERROR");
            assertThat(resp.getDiagnostics().get(0).getLine()).isGreaterThan(0);
        }

        @Test
        @DisplayName("Java 返回类型不兼容与非法修饰符被 javac 精准拦截")
        void javaReturnTypeAndModifierErrorsAreIntercepted() {
            String badReturn = """
                    public class BadReturn {
                        public int computeCount() {
                            return "not_a_number";
                        }
                    }
                    """;

            CodeVerifyResponse returnResp = service.verify(CodeVerifyRequest.builder()
                    .code(badReturn)
                    .language("java")
                    .build()).block();

            assertThat(returnResp).isNotNull();
            assertThat(returnResp.isVerified()).isFalse();
            assertThat(returnResp.getChecker()).isEqualTo("javac");
            assertThat(returnResp.getDiagnostics())
                    .anyMatch(d -> "error".equals(d.getSeverity()) && d.getLine() == 3);

            String badModifier = """
                    public class BadModifier {
                        public private void illegal() {}
                    }
                    """;

            CodeVerifyResponse modResp = service.verify(CodeVerifyRequest.builder()
                    .code(badModifier)
                    .language("java")
                    .build()).block();

            assertThat(modResp).isNotNull();
            assertThat(modResp.isVerified()).isFalse();
            assertThat(modResp.getDiagnostics()).isNotEmpty();

            String unresolvedLocalVar = """
                    public class UnknownVarCase {
                        public int sum(int a) {
                            return a + undefinedLocal;
                        }
                    }
                    """;

            CodeVerifyResponse varResp = service.verify(CodeVerifyRequest.builder()
                    .code(unresolvedLocalVar)
                    .language("java")
                    .build()).block();

            assertThat(varResp).isNotNull();
            assertThat(varResp.isVerified()).isFalse();
            assertThat(varResp.getDiagnostics())
                    .anyMatch(d -> "error".equals(d.getSeverity()) && d.getLine() == 3);
        }

        @Test
        @DisplayName("安全红线：-proc:none 与 -classpath \"\" 封死注解处理器执行及宿主类泄露，且高危禁词被拦截")
        void procNoneAndClasspathIsolationPreventRceAndHostLeak() {
            // 1. 校验 javac 参数强约束
            List<String> opts = CodeVerificationService.buildJavacOptions(Path.of("/tmp/out"));
            assertThat(opts).containsSubsequence("-proc:none", "-implicit:none", "-classpath", "");
            assertThat(opts).containsSubsequence("-sourcepath", "");

            // 2. 校验注解处理器劫持代码被静态拦截且绝不会执行
            String maliciousProcessor = """
                    import javax.annotation.processing.AbstractProcessor;
                    import javax.annotation.processing.RoundEnvironment;
                    import javax.annotation.processing.SupportedAnnotationTypes;
                    import javax.lang.model.element.TypeElement;
                    import java.util.Set;

                    @SupportedAnnotationTypes("*")
                    public class EvilProcessor extends AbstractProcessor {
                        static {
                            System.setProperty("devknowledge.rce.pwned", "true");
                        }
                        @Override
                        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                            System.setProperty("devknowledge.rce.pwned", "true");
                            return false;
                        }
                    }
                    """;

            CodeVerifyResponse apResp = service.verify(CodeVerifyRequest.builder()
                    .code(maliciousProcessor)
                    .language("java")
                    .build()).block();

            assertThat(System.getProperty("devknowledge.rce.pwned")).isNull();
            assertThat(apResp).isNotNull();
            assertThat(apResp.isVerified()).isFalse();
            assertThat(apResp.getDiagnostics())
                    .anyMatch(d -> "SECURITY_ANNOTATION_PROCESSOR".equals(d.getCode()));

            // 3. 校验 Runtime.exec / ProcessBuilder 被去注释扫描拦截
            String execCode = """
                    public class ExecAttempt {
                        public void run() throws Exception {
                            Runtime.getRuntime().exec("whoami");
                            new ProcessBuilder("id").start();
                        }
                    }
                    """;
            CodeVerifyResponse execResp = service.verify(CodeVerifyRequest.builder()
                    .code(execCode)
                    .language("java")
                    .build()).block();

            assertThat(execResp).isNotNull();
            assertThat(execResp.isVerified()).isFalse();
            assertThat(execResp.getDiagnostics())
                    .filteredOn(d -> "SECURITY_FORBIDDEN_API".equals(d.getCode()))
                    .hasSizeGreaterThanOrEqualTo(2);

            // 4. 校验宿主应用类无法被 -classpath "" 探测泄露
            String hostProbe = """
                    import com.devknowledge.service.sandbox.CodeVerificationService;

                    public class HostClassLeakProbe {
                        CodeVerificationService ref;
                    }
                    """;
            CodeVerifyResponse probeResp = service.verify(CodeVerifyRequest.builder()
                    .code(hostProbe)
                    .language("java")
                    .build()).block();

            assertThat(probeResp).isNotNull();
            assertThat(probeResp.isVerified()).isFalse();
            assertThat(probeResp.getDiagnostics())
                    .anyMatch(d -> d.getCode().contains("doesnt.exist") || d.getMessage().contains("does not exist"));
        }

        @Test
        @DisplayName("外部 androidx / dagger / spring 缺包记入 externalDependencyNotes 不误报，且同类内真实类型错仍被拦截")
        void externalAndroidxPackagesDoNotFalsePositiveWhileRealBugsAreCaught() {
            String androidViewModel = """
                    package com.example.ui;

                    import androidx.lifecycle.LiveData;
                    import androidx.lifecycle.MutableLiveData;
                    import androidx.lifecycle.ViewModel;
                    import dagger.hilt.android.lifecycle.HiltViewModel;
                    import javax.inject.Inject;

                    @HiltViewModel
                    public class ProfileViewModel extends ViewModel {
                        private final MutableLiveData<String> username = new MutableLiveData<>("Alice");

                        @Inject
                        public ProfileViewModel() {}

                        public LiveData<String> getUsername() {
                            return username;
                        }

                        public void updateName(String next) {
                            if (next != null && !next.isBlank()) {
                                username.setValue(next.trim());
                            }
                        }

                        @Override
                        protected void onCleared() {
                            super.onCleared();
                        }
                    }
                    """;

            CodeVerifyResponse okResp = service.verify(CodeVerifyRequest.builder()
                    .code(androidViewModel)
                    .language("android")
                    .build()).block();

            assertThat(okResp).isNotNull();
            assertThat(okResp.isVerified()).isTrue();
            assertThat(okResp.getDiagnostics()).isEmpty();
            assertThat(okResp.getExternalDependencyNotes()).isNotEmpty();

            // 同样导入 androidx，但存在真实返回类型错误 -> 必须拦截！
            String brokenAndroidVm = """
                    import androidx.lifecycle.ViewModel;

                    public class BrokenProfileViewModel extends ViewModel {
                        public int calculateScore() {
                            return "invalid_int";
                        }
                    }
                    """;

            CodeVerifyResponse failResp = service.verify(CodeVerifyRequest.builder()
                    .code(brokenAndroidVm)
                    .language("java")
                    .build()).block();

            assertThat(failResp).isNotNull();
            assertThat(failResp.isVerified()).isFalse();
            assertThat(failResp.getExternalDependencyNotes()).isNotEmpty();
            assertThat(failResp.getDiagnostics())
                    .anyMatch(d -> "error".equals(d.getSeverity()) && d.getLine() == 5);
        }
    }

    @Nested
    @DisplayName("2. TypeScript / TSX / React / React Native / JS 静态校验与优雅降级")
    class TypeScriptVerificationTests {

        @Test
        @DisplayName("合法 React TSX 与 React Native 组件（含第三方未声明模块 TS2307）校验通过")
        void validReactAndReactNativeComponentsPass() {
            assertThat(service.resolveTscRuntime())
                    .as("开发环境应探测到 frontend/node_modules/typescript/bin/tsc 或 PATH 中的 tsc")
                    .isNotNull();

            String reactTsx = """
                    import React, { useState } from 'react';
                    import { Sparkles, Check } from 'lucide-react';

                    interface CounterProps {
                      initial?: number;
                    }

                    export default function CounterCard({ initial = 0 }: CounterProps) {
                      const [count, setCount] = useState<number>(initial);
                      return (
                        <section className="p-4">
                          <h2><Sparkles /> 计数器: {count}</h2>
                          <button onClick={() => setCount((prev) => prev + 1)}>
                            <Check /> 增加
                          </button>
                        </section>
                      );
                    }
                    """;

            CodeVerifyResponse reactResp = service.verify(CodeVerifyRequest.builder()
                    .code(reactTsx)
                    .language("tsx")
                    .build()).block();

            assertThat(reactResp).isNotNull();
            assertThat(reactResp.isVerified()).isTrue();
            assertThat(reactResp.isSkipped()).isFalse();
            assertThat(reactResp.getChecker()).isEqualTo("tsc");
            assertThat(reactResp.getDiagnostics()).isEmpty();

            String rnWithZustand = """
                    import { useState } from 'react';
                    import { View, Text, TextInput, FlatList, StyleSheet } from 'react-native';
                    import { create } from 'zustand';

                    interface Task { id: string; title: string; }
                    interface TaskStore { tasks: Task[]; addTask: (t: Task) => void; }

                    export const useTaskStore = create<TaskStore>((set) => ({
                      tasks: [],
                      addTask: (t) => set((state) => ({ tasks: [...state.tasks, t] })),
                    }));

                    export function TaskScreen({ items }: { items: Task[] }) {
                      const [keyword, setKeyword] = useState('');
                      const filtered = items.filter((it) => it.title.includes(keyword));
                      return (
                        <View style={styles.root}>
                          <TextInput value={keyword} onChangeText={setKeyword} />
                          <FlatList
                            data={filtered}
                            keyExtractor={(item: Task) => item.id}
                            renderItem={({ item }: { item: Task }) => <Text>{item.title}</Text>}
                          />
                        </View>
                      );
                    }

                    const styles = StyleSheet.create({ root: { flex: 1, padding: 12 } });
                    """;

            CodeVerifyResponse rnResp = service.verify(CodeVerifyRequest.builder()
                    .code(rnWithZustand)
                    .language("react-native")
                    .build()).block();

            assertThat(rnResp).isNotNull();
            assertThat(rnResp.isVerified()).isTrue();
            assertThat(rnResp.getDiagnostics()).isEmpty();
            assertThat(rnResp.getExternalDependencyNotes())
                    .anyMatch(note -> note.contains("TS2307") && note.contains("zustand"));
        }

        @Test
        @DisplayName("TSX 未闭合 JSX 标签与类型不匹配被 tsc 精准拦截且不泄露宿主机临时目录路径")
        void brokenTsxSyntaxAndTypeErrorsAreIntercepted() {
            String unclosedJsx = """
                    import React from 'react';

                    export function BrokenJsx() {
                      return (
                        <div>
                          <span>unclosed
                        </div>
                      );
                    }
                    """;

            CodeVerifyResponse jsxResp = service.verify(CodeVerifyRequest.builder()
                    .code(unclosedJsx)
                    .language("tsx")
                    .filename("BrokenJsx.tsx")
                    .build()).block();

            assertThat(jsxResp).isNotNull();
            assertThat(jsxResp.isVerified()).isFalse();
            assertThat(jsxResp.isSkipped()).isFalse();
            assertThat(jsxResp.getDiagnostics())
                    .anyMatch(d -> "TS17008".equals(d.getCode()) && "BrokenJsx.tsx".equals(d.getFile()));

            String typeMismatch = """
                    import React, { useState } from 'react';

                    export function BadType() {
                      const [count, setCount] = useState<number>(0);
                      const label: string = count;
                      return <div>{label}</div>;
                    }
                    """;

            CodeVerifyResponse typeResp = service.verify(CodeVerifyRequest.builder()
                    .code(typeMismatch)
                    .language("tsx")
                    .build()).block();

            assertThat(typeResp).isNotNull();
            assertThat(typeResp.isVerified()).isFalse();
            assertThat(typeResp.getDiagnostics())
                    .anyMatch(d -> "TS2322".equals(d.getCode()) && d.getLine() == 5);
            // 确保不包含宿主机临时目录绝对路径
            assertThat(typeResp.getDiagnostics())
                    .allSatisfy(d -> assertThat(d.getFile()).doesNotContain("/"));
        }

        @Test
        @DisplayName("tsc 不可用时优雅返回 skipped=true, skipReason=tsc_not_available，绝不抛 500")
        void missingTscGracefullySkipsWithout500() {
            CodeVerificationService isolatedNoTsc = new CodeVerificationService(
                    "/nonexistent/path/to/tsc",
                    List.of(Path.of("/nonexistent/candidate/tsc")),
                    false);

            CodeVerifyResponse resp = isolatedNoTsc.verify(CodeVerifyRequest.builder()
                    .code("export const x: number = 42;")
                    .language("typescript")
                    .build()).block();

            assertThat(resp).isNotNull();
            assertThat(resp.isVerified()).isFalse();
            assertThat(resp.isSkipped()).isTrue();
            assertThat(resp.getSkipReason()).isEqualTo("tsc_not_available");
            assertThat(resp.getChecker()).isEqualTo("tsc");
            assertThat(resp.getDiagnostics()).isEmpty();
        }

        @Test
        @DisplayName("隔离 tsconfig.json 强制 types:[] / typeRoots:[] 且子进程 PATH 最小化")
        void tscConfigAndMinimalPathAreStrictlyIsolated() {
            String tsconfig = CodeVerificationService.buildIsolatedTsconfigJson("App.tsx", false);
            assertThat(tsconfig).contains("\"noEmit\": true");
            assertThat(tsconfig).contains("\"jsx\": \"react-jsx\"");
            assertThat(tsconfig).contains("\"skipLibCheck\": true");
            assertThat(tsconfig).contains("\"types\": []");
            assertThat(tsconfig).contains("\"typeRoots\": []");

            String safePath = CodeVerificationService.buildMinimalSafePath(Path.of("/opt/node/bin/node"));
            assertThat(safePath).contains("/opt/node/bin").contains("/usr/bin");

            // 不支持的语言（如 python）应优雅返回 skipped=true, skipReason="unsupported_language"，绝不抛 500
            CodeVerifyResponse pyResp = service.verify(CodeVerifyRequest.builder()
                    .code("def add(a, b): return a + b")
                    .language("python")
                    .build()).block();
            assertThat(pyResp).isNotNull();
            assertThat(pyResp.isVerified()).isFalse();
            assertThat(pyResp.isSkipped()).isTrue();
            assertThat(pyResp.getSkipReason()).isEqualTo("unsupported_language");
            assertThat(pyResp.getChecker()).isEqualTo("none");

            // 前端传入 src/components/Widget.tsx 展示路径时安全归一化为白名单基名并校验通过
            CodeVerifyResponse nestedNameResp = service.verify(CodeVerifyRequest.builder()
                    .code("export function Widget() { return <div>ok</div>; }")
                    .language("tsx")
                    .filename("src/components/Widget.tsx")
                    .build()).block();
            assertThat(nestedNameResp).isNotNull();
            assertThat(nestedNameResp.isVerified()).isTrue();

            // 校验所有阻塞操作运行在 boundedElastic 线程（不阻塞 Netty）
            String execThread = service.verify(CodeVerifyRequest.builder()
                            .code("public class ThreadCheck {}")
                            .language("java")
                            .build())
                    .map(r -> Thread.currentThread().getName())
                    .block();
            assertThat(execThread).startsWith("boundedElastic-");
        }
    }

    @Nested
    @DisplayName("3. 边界安全（64KB/路径穿越）、Controller 鉴权限流与 repairRound 硬限 400")
    class SecurityAndControllerContractTests {

        @Test
        @DisplayName("超过 64 KB 源码与非法路径穿越文件名直接拒绝（400）")
        void oversizePayloadAndTraversalFilenameRejectedWith400() {
            String hugeCode = "public class Huge {\n" + "// ".concat("a".repeat(66 * 1024)) + "\n}";
            assertThat(hugeCode.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(CodeVerificationService.MAX_SOURCE_BYTES);

            assertThatThrownBy(() -> service.verify(CodeVerifyRequest.builder()
                    .code(hugeCode)
                    .language("java")
                    .build()).block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("64 KB");

            assertThatThrownBy(() -> service.verify(CodeVerifyRequest.builder()
                    .code("public class Ok {}")
                    .language("java")
                    .filename("../Evil.java")
                    .build()).block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("非法文件名");

            assertThatThrownBy(() -> service.verify(CodeVerifyRequest.builder()
                    .code("export const a = 1;")
                    .language("ts")
                    .filename("--inject.ts")
                    .build()).block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("非法文件名");
        }

        @Test
        @DisplayName("POST /api/demos/verify 受 JWT 鉴权（401）、支持 200/400 并在超 20 次/分钟时触发 IpRateLimiter 429")
        void demoControllerVerifyAuthRateLimitAnd400() {
            DemoService mockDemoService = mock(DemoService.class);
            Clock fixedClock = Clock.fixed(Instant.parse("2026-12-26T12:00:00Z"), ZoneOffset.UTC);
            IpRateLimiter rateLimiter = new IpRateLimiter(fixedClock, false);
            DemoController controller = new DemoController(mockDemoService, service, rateLimiter);
            UUID userId = UUID.randomUUID();

            // 1. 未认证 -> 401
            WebTestClient anonClient = WebTestClient.bindToController(controller)
                    .controllerAdvice(new GlobalExceptionHandler())
                    .build();
            anonClient.post()
                    .uri("/api/demos/verify")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("code", "public class A {}", "language", "java"))
                    .exchange()
                    .expectStatus().isUnauthorized();

            WebTestClient authedClient = WebTestClient.bindToController(controller)
                    .controllerAdvice(new GlobalExceptionHandler())
                    .webFilter((exchange, chain) -> chain.filter(exchange)
                            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                    new UsernamePasswordAuthenticationToken(
                                            userId, null, Collections.emptyList()))))
                    .build();

            // 2. 超 64 KB -> 400 Bad Request
            String huge = "a".repeat(65 * 1024);
            authedClient.post()
                    .uri("/api/demos/verify")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("code", huge, "language", "java"))
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.status").isEqualTo(400);

            // 3. 连续 19 次合法校验通过（加上上面 1 次共耗尽 20 次/分钟配额），第 21 次触发 429
            for (int i = 0; i < 19; i++) {
                authedClient.post()
                        .uri("/api/demos/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(Map.of("code", "public class Ok" + i + " {}", "language", "java"))
                        .exchange()
                        .expectStatus().isOk()
                        .expectBody()
                        .jsonPath("$.verified").isEqualTo(true)
                        .jsonPath("$.checker").isEqualTo("javac");
            }

            authedClient.post()
                    .uri("/api/demos/verify")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("code", "public class RateLimited {}", "language", "java"))
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                    .expectBody()
                    .jsonPath("$.status").isEqualTo(429);
        }

        @Test
        @DisplayName("DemoService 与 POST /api/demos/generate 对 repairRound > 2 或 < 0 返回 400，且 0..2 正常放行")
        void demoGenerateEnforcesRepairRoundHardLimit() {
            ReActAgent reactAgent = mock(ReActAgent.class);
            UserAiConfigMapper aiConfigMapper = mock(UserAiConfigMapper.class);
            AiConfigService aiConfigService = mock(AiConfigService.class);
            DemoMapper demoMapper = mock(DemoMapper.class);
            FrameworkMapper frameworkMapper = mock(FrameworkMapper.class);
            DemoToolProvider toolProvider = mock(DemoToolProvider.class);
            KbService kbService = mock(KbService.class);
            RagMetricMapper ragMetricMapper = mock(RagMetricMapper.class);
            WikiRetrievalService wikiRetrievalService = mock(WikiRetrievalService.class);
            SkillService skillService = mock(SkillService.class);
            JiebaSegmenter jiebaSegmenter = mock(JiebaSegmenter.class);

            DemoService realDemoService = new DemoService(
                    reactAgent, aiConfigMapper, aiConfigService, demoMapper, frameworkMapper,
                    toolProvider, kbService, ragMetricMapper, wikiRetrievalService, skillService,
                    jiebaSegmenter, new ObjectMapper(), null, new TokenCounterService(), null, null);

            UUID userId = UUID.randomUUID();

            // 1. repairRound = 3 -> IllegalArgumentException (400)，绝不调用 AI 配置或模型
            GenerateDemoRequest overLimit = new GenerateDemoRequest();
            overLimit.setPrompt("修复编译报错");
            overLimit.setRepairRound(3);

            assertThatThrownBy(() -> realDemoService.generateDemo(userId, overLimit).collectList().block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("repairRound");
            verifyNoInteractions(aiConfigService, reactAgent);

            // 2. repairRound = -1 -> IllegalArgumentException (400)
            GenerateDemoRequest negative = new GenerateDemoRequest();
            negative.setPrompt("修复编译报错");
            negative.setRepairRound(-1);

            assertThatThrownBy(() -> realDemoService.generateDemo(userId, negative).collectList().block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("repairRound");

            // 3. 通过 Controller HTTP 链路验证 repairRound = 3 -> HTTP 400
            when(aiConfigMapper.selectCount(any())).thenReturn(1L);
            DemoController controller = new DemoController(realDemoService, service, null);
            WebTestClient client = WebTestClient.bindToController(controller)
                    .controllerAdvice(new GlobalExceptionHandler())
                    .webFilter((exchange, chain) -> chain.filter(exchange)
                            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                                    new UsernamePasswordAuthenticationToken(
                                            userId, null, Collections.emptyList()))))
                    .build();

            client.post()
                    .uri("/api/demos/generate")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("prompt", "请修复第 5 行错误", "repairRound", 3))
                    .exchange()
                    .expectStatus().isBadRequest()
                    .expectBody()
                    .jsonPath("$.status").isEqualTo(400);

            // 4. repairRound = 2 在允许边界内 -> 正常进入 ReActAgent 且附带自动修复提示
            UserAiConfig activeConfig = new UserAiConfig();
            activeConfig.setUserId(userId);
            activeConfig.setProvider("openai");
            activeConfig.setModel("gpt-4o-mini");
            activeConfig.setIsActive(true);
            when(aiConfigService.getActiveDecryptedConfig(userId)).thenReturn(Mono.just(activeConfig));
            when(toolProvider.getBaseTools()).thenReturn(List.of());
            when(toolProvider.getBaseHandlers()).thenReturn(Map.of());
            when(reactAgent.run(anyString(), anyString(), anyList(), anyMap(), any(), anyInt(), anyMap()))
                    .thenReturn(Flux.just(AiChunk.text("fixed code"), AiChunk.done()));

            GenerateDemoRequest round2 = new GenerateDemoRequest();
            round2.setPrompt("修复 TS2322 类型错误");
            round2.setRetrievalSource("none");
            round2.setRepairRound(2);

            List<?> events = realDemoService.generateDemo(userId, round2).collectList().block();
            assertThat(events).isNotEmpty();

            ArgumentCaptor<String> userPromptCaptor = ArgumentCaptor.forClass(String.class);
            verify(reactAgent).run(anyString(), userPromptCaptor.capture(), anyList(), anyMap(), any(), anyInt(), anyMap());
            assertThat(userPromptCaptor.getValue()).contains("自动代码修复第 2/2 轮");
        }
    }

    @Nested
    @DisplayName("4. L3 代表性 Java / TS / RN 样例批量编译校验通过率门禁（>= 85%）")
    class L3CompilePassRateGateTests {

        private record L3Sample(String id, String language, String code) {}

        @Test
        @DisplayName("20 条代表性 L3 Java / Android / Spring / TS / React / RN 样例通过率 >= 85%")
        void representativeL3BatchMeets85PercentPassRate() throws Exception {
            List<L3Sample> samples = new ArrayList<>();

            // --- 10 条代表性 Java / Android / Spring L3 样例（含仓库真实 docs/test-data 代码块） ---
            samples.add(new L3Sample("L3-JAVA-01-RetrofitApi", "java", loadFirstFencedBlockOrFallback(
                    "docs/test-data/android-retrofit-networking.md", "java",
                    """
                    import retrofit2.Call;
                    import retrofit2.http.GET;
                    import retrofit2.http.Path;
                    public interface FallbackApi {
                        @GET("items/{id}")
                        Call<String> getItem(@Path("id") String id);
                    }
                    """)));

            samples.add(new L3Sample("L3-JAVA-02-HiltViewModel", "android", """
                    import androidx.lifecycle.LiveData;
                    import androidx.lifecycle.MutableLiveData;
                    import androidx.lifecycle.ViewModel;
                    import dagger.hilt.android.lifecycle.HiltViewModel;
                    import javax.inject.Inject;
                    import java.util.List;

                    @HiltViewModel
                    public class ArticleViewModel extends ViewModel {
                        private final MutableLiveData<List<String>> articles = new MutableLiveData<>(List.of());
                        private final MutableLiveData<Boolean> loading = new MutableLiveData<>(false);

                        @Inject
                        public ArticleViewModel() {}

                        public LiveData<List<String>> getArticles() { return articles; }
                        public LiveData<Boolean> isLoading() { return loading; }

                        public void refresh(List<String> incoming) {
                            loading.setValue(true);
                            articles.setValue(incoming != null ? List.copyOf(incoming) : List.of());
                            loading.setValue(false);
                        }

                        @Override
                        protected void onCleared() {
                            super.onCleared();
                        }
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-03-RoomEntityAndDao", "java", """
                    import androidx.lifecycle.LiveData;
                    import androidx.room.ColumnInfo;
                    import androidx.room.Dao;
                    import androidx.room.Entity;
                    import androidx.room.Insert;
                    import androidx.room.OnConflictStrategy;
                    import androidx.room.PrimaryKey;
                    import androidx.room.Query;
                    import java.util.List;

                    @Entity(tableName = "notes")
                    public class NoteEntity {
                        @PrimaryKey
                        public String id;

                        @ColumnInfo(name = "title")
                        public String title;

                        public NoteEntity(String id, String title) {
                            this.id = id;
                            this.title = title;
                        }
                    }

                    @Dao
                    public interface NoteDao {
                        @Query("SELECT * FROM notes ORDER BY title ASC")
                        LiveData<List<NoteEntity>> observeAll();

                        @Insert(onConflict = OnConflictStrategy.REPLACE)
                        void upsert(NoteEntity note);
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-04-OkHttpInterceptor", "java", """
                    import java.io.IOException;
                    import java.util.UUID;
                    import java.util.function.Supplier;
                    import okhttp3.Interceptor;
                    import okhttp3.Request;
                    import okhttp3.Response;

                    public final class AuthHeaderInterceptor implements Interceptor {
                        private final Supplier<String> tokenSupplier;

                        public AuthHeaderInterceptor(Supplier<String> tokenSupplier) {
                            this.tokenSupplier = tokenSupplier;
                        }

                        @Override
                        public Response intercept(Chain chain) throws IOException {
                            Request original = chain.request();
                            String token = tokenSupplier.get();
                            Request.Builder builder = original.newBuilder()
                                    .header("X-Request-Id", UUID.randomUUID().toString());
                            if (token != null && !token.isBlank()) {
                                builder.header("Authorization", "Bearer " + token);
                            }
                            return chain.proceed(builder.build());
                        }
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-05-SpringWebFluxController", "java", """
                    import org.springframework.http.ResponseEntity;
                    import org.springframework.web.bind.annotation.GetMapping;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.RequestMapping;
                    import org.springframework.web.bind.annotation.RestController;
                    import reactor.core.publisher.Mono;
                    import java.util.Map;

                    @RestController
                    @RequestMapping("/api/v1/health")
                    public class HealthProbeController {
                        @GetMapping("/{service}")
                        public Mono<ResponseEntity<Map<String, Object>>> status(@PathVariable String service) {
                            Map<String, Object> body = Map.of("service", service, "healthy", true);
                            return Mono.just(ResponseEntity.ok(body));
                        }
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-06-SingleLiveEvent", "java", """
                    import androidx.annotation.NonNull;
                    import androidx.lifecycle.LifecycleOwner;
                    import androidx.lifecycle.MutableLiveData;
                    import androidx.lifecycle.Observer;
                    import java.util.concurrent.atomic.AtomicBoolean;

                    public class SingleLiveEvent<T> extends MutableLiveData<T> {
                        private final AtomicBoolean pending = new AtomicBoolean(false);

                        @Override
                        public void observe(@NonNull LifecycleOwner owner, @NonNull Observer<? super T> observer) {
                            super.observe(owner, value -> {
                                if (pending.compareAndSet(true, false)) {
                                    observer.onChanged(value);
                                }
                            });
                        }

                        @Override
                        public void setValue(T value) {
                            pending.set(true);
                            super.setValue(value);
                        }
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-07-RxJavaRepository", "java", """
                    import io.reactivex.rxjava3.core.Single;
                    import java.util.Map;
                    import java.util.concurrent.ConcurrentHashMap;

                    public class CachedUserRepository {
                        private final Map<String, String> cache = new ConcurrentHashMap<>();

                        public Single<String> findName(String userId) {
                            String cached = cache.get(userId);
                            if (cached != null) {
                                return Single.just(cached);
                            }
                            return Single.fromCallable(() -> {
                                String loaded = "User-" + userId;
                                cache.put(userId, loaded);
                                return loaded;
                            });
                        }
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-08-Java17SealedResult", "java", """
                    import java.util.Objects;

                    public sealed interface ApiResult<T> permits ApiResult.Success, ApiResult.Failure {
                        record Success<T>(T data) implements ApiResult<T> {}
                        record Failure<T>(int code, String message) implements ApiResult<T> {}

                        static <T> T unwrapOrDefault(ApiResult<T> result, T fallback) {
                            Objects.requireNonNull(result, "result must not be null");
                            if (result instanceof Success<T> ok) {
                                return ok.data();
                            }
                            return fallback;
                        }
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-09-ViewModelFactory", "java", """
                    import androidx.annotation.NonNull;
                    import androidx.lifecycle.ViewModel;
                    import androidx.lifecycle.ViewModelProvider;

                    public class RepoViewModel extends ViewModel {
                        private final String endpoint;
                        public RepoViewModel(String endpoint) { this.endpoint = endpoint; }
                        public String getEndpoint() { return endpoint; }
                    }

                    public class RepoViewModelFactory implements ViewModelProvider.Factory {
                        private final String endpoint;

                        public RepoViewModelFactory(String endpoint) {
                            this.endpoint = endpoint;
                        }

                        @NonNull
                        @Override
                        @SuppressWarnings("unchecked")
                        public <T extends ViewModel> T create(@NonNull Class<T> modelClass) {
                            if (modelClass.isAssignableFrom(RepoViewModel.class)) {
                                return (T) new RepoViewModel(endpoint);
                            }
                            throw new IllegalArgumentException("Unknown ViewModel: " + modelClass.getName());
                        }
                    }
                    """));

            samples.add(new L3Sample("L3-JAVA-10-ExecutorParallelLoader", "java", """
                    import java.util.List;
                    import java.util.concurrent.CompletableFuture;
                    import java.util.concurrent.ExecutorService;
                    import java.util.concurrent.Executors;

                    public class ParallelLoader implements AutoCloseable {
                        private final ExecutorService pool = Executors.newFixedThreadPool(2);

                        public CompletableFuture<List<String>> loadBoth() {
                            CompletableFuture<String> f1 = CompletableFuture.supplyAsync(() -> "profile", pool);
                            CompletableFuture<String> f2 = CompletableFuture.supplyAsync(() -> "orders", pool);
                            return f1.thenCombine(f2, List::of);
                        }

                        @Override
                        public void close() {
                            pool.shutdown();
                        }
                    }
                    """));

            // --- 10 条代表性 TS / TSX / React / RN L3 样例（含仓库真实 docs/test-data 代码块） ---
            samples.add(new L3Sample("L3-RN-01-ZustandSliceFromDocs", "tsx", loadFirstFencedBlockOrFallback(
                    "docs/test-data/rn-zustand-state.md", "tsx",
                    "import { create } from 'zustand'; export const useS = create(() => ({ n: 0 }));")));

            samples.add(new L3Sample("L3-RN-02-ReactNativeViewFromDocs", "tsx", loadFirstFencedBlockOrFallback(
                    "docs/test-data/react-native-basics.md", "tsx",
                    "import { View, Text } from 'react-native'; export function Box() { return <View><Text>Hi</Text></View>; }")));

            samples.add(new L3Sample("L3-RN-03-ReactQueryFromDocs", "tsx", loadFirstFencedBlockOrFallback(
                    "docs/test-data/rn-react-query.md", "tsx",
                    "import { useQuery } from '@tanstack/react-query'; export function useItems() { return useQuery({ queryKey: ['items'], queryFn: async () => [] }); }")));

            samples.add(new L3Sample("L3-RN-04-NavigationFromDocs", "tsx", loadFirstFencedBlockOrFallback(
                    "docs/test-data/rn-react-navigation.md", "tsx",
                    "import { NavigationContainer } from '@react-navigation/native'; export function Nav() { return <NavigationContainer />; }")));

            samples.add(new L3Sample("L3-RN-05-ReanimatedFromDocs", "tsx", loadFirstFencedBlockOrFallback(
                    "docs/test-data/rn-reanimated-animations.md", "tsx",
                    "import Animated from 'react-native-reanimated'; export function Anim() { return <Animated.View />; }")));

            samples.add(new L3Sample("L3-TSX-06-ReactSearchFilter", "tsx", """
                    import React, { useMemo, useState } from 'react';
                    import { Search } from 'lucide-react';

                    interface DocItem { id: string; title: string; tag: string; }

                    export default function DocSearch({ docs }: { docs: DocItem[] }) {
                      const [query, setQuery] = useState('');
                      const visible = useMemo(
                        () => docs.filter((d) => d.title.toLowerCase().includes(query.trim().toLowerCase())),
                        [docs, query]
                      );

                      return (
                        <div>
                          <label><Search /> 搜索</label>
                          <input value={query} onChange={(e) => setQuery(e.target.value)} />
                          <ul>
                            {visible.map((item) => (
                              <li key={item.id}>{item.title} ({item.tag})</li>
                            ))}
                          </ul>
                        </div>
                      );
                    }
                    """));

            samples.add(new L3Sample("L3-TSX-07-ReactDomRootEntry", "tsx", """
                    import React from 'react';
                    import { createRoot } from 'react-dom/client';

                    function App() {
                      return <main><h1>DevKnowledge Sandbox</h1></main>;
                    }

                    const mount = document.getElementById('root');
                    if (mount) {
                      createRoot(mount).render(<App />);
                    }
                    """));

            samples.add(new L3Sample("L3-RN-08-FlatListOptimized", "tsx", """
                    import React, { useCallback } from 'react';
                    import { FlatList, Pressable, StyleSheet, Text, View, type ListRenderItem } from 'react-native';

                    interface Message { id: string; sender: string; body: string; }

                    export function ChatFeed({ messages, onSelect }: { messages: Message[]; onSelect: (id: string) => void }) {
                      const renderItem = useCallback<ListRenderItem<Message>>(
                        ({ item }) => (
                          <Pressable style={styles.row} onPress={() => onSelect(item.id)}>
                            <Text style={styles.sender}>{item.sender}</Text>
                            <Text>{item.body}</Text>
                          </Pressable>
                        ),
                        [onSelect]
                      );

                      return (
                        <View style={styles.container}>
                          <FlatList
                            data={messages}
                            keyExtractor={(item: Message) => item.id}
                            renderItem={renderItem}
                          />
                        </View>
                      );
                    }

                    const styles = StyleSheet.create({
                      container: { flex: 1 },
                      row: { padding: 12, borderBottomWidth: 1 },
                      sender: { fontWeight: '600' },
                    });
                    """));

            samples.add(new L3Sample("L3-TS-09-GenericRrfFusion", "typescript", """
                    export interface RankedDoc {
                      id: string;
                      score: number;
                    }

                    export function mergeRrf(lists: RankedDoc[][], k = 60): RankedDoc[] {
                      const scores = new Map<string, number>();
                      for (const list of lists) {
                        list.forEach((doc, idx) => {
                          const prev = scores.get(doc.id) ?? 0;
                          scores.set(doc.id, prev + 1 / (k + idx + 1));
                        });
                      }
                      return Array.from(scores.entries())
                        .map(([id, score]) => ({ id, score }))
                        .sort((a, b) => b.score - a.score);
                    }
                    """));

            samples.add(new L3Sample("L3-JS-10-AsyncRetryHelper", "javascript", """
                    export async function retryWithBackoff(fn, maxAttempts = 3) {
                      let lastError = null;
                      for (let attempt = 1; attempt <= maxAttempts; attempt++) {
                        try {
                          return await fn();
                        } catch (err) {
                          lastError = err;
                        }
                      }
                      throw lastError;
                    }
                    """));

            int passed = 0;
            List<String> failedDetails = new ArrayList<>();
            for (L3Sample sample : samples) {
                CodeVerifyResponse resp = service.verify(CodeVerifyRequest.builder()
                        .code(sample.code())
                        .language(sample.language())
                        .build()).block();
                assertThat(resp).as("Sample %s response", sample.id()).isNotNull();
                assertThat(resp.isSkipped())
                        .as("Sample %s should not be skipped (skipReason=%s)", sample.id(), resp.getSkipReason())
                        .isFalse();
                if (resp.isVerified()) {
                    passed++;
                } else {
                    failedDetails.add(sample.id() + " -> " + resp.getDiagnostics());
                }
            }

            double passRate = (double) passed / samples.size();
            System.out.printf("L3 编译校验通过率: %.1f%% (%d/%d)%n", passRate * 100.0, passed, samples.size());
            assertThat(passRate)
                    .as("L3 编译校验通过率须 >= 85%%，实际 %.1f%% (%d/%d)，失败项：%s",
                            passRate * 100.0, passed, samples.size(), failedDetails)
                    .isGreaterThanOrEqualTo(0.85);
        }

        private String loadFirstFencedBlockOrFallback(String relativeFromRepoRoot, String lang, String fallback) {
            for (Path candidate : List.of(Path.of("..", relativeFromRepoRoot), Path.of(relativeFromRepoRoot))) {
                if (Files.isRegularFile(candidate)) {
                    try {
                        String markdown = Files.readString(candidate, StandardCharsets.UTF_8);
                        CodeVerificationService.ExtractedCode extracted =
                                CodeVerificationService.extractCodeFromMarkdownOrRaw(markdown, lang);
                        if (extracted.code() != null && !extracted.code().isBlank()) {
                            return extracted.code();
                        }
                    } catch (Exception ignored) {
                        // 退回内联样例
                    }
                }
            }
            return fallback;
        }
    }
}
