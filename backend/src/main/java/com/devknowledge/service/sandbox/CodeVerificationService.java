package com.devknowledge.service.sandbox;

import com.devknowledge.dto.CodeVerifyRequest;
import com.devknowledge.dto.CodeVerifyResponse;
import com.devknowledge.dto.CodeVerifyResponse.Diagnostic;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Problem;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 后端零 RCE 无外网受控静态代码校验服务（P2-T05）。
 * <p>
 * 核心安全红线（严防 OWASP ASI05 RCE）：
 * 1. 严禁执行任何用户代码进程（不调用 {@code java}/{@code node} 运行用户脚本，不使用 {@code sh -c} Shell 字符串）；
 * 2. 全部阻塞校验（JavaParser AST、{@code ToolProvider.getSystemJavaCompiler()}、{@code tsc --noEmit} 子进程与临时文件 IO）
 *    严格运行于 {@link Schedulers#boundedElastic()}，Netty 线程零 {@code .block()}；
 * 3. 单次源码总大小硬限 64 KB（超限返回 400），文件名严格匹配白名单正则且校验目录边界，{@code finally} 递归彻底删除临时目录；
 * 4. Java 编译器强制传参 {@code -proc:none -implicit:none -classpath "" -sourcepath "" -d <tmpOut>}，
 *    彻底封死 AnnotationProcessor RCE 与宿主类泄露；
 * 5. TypeScript 校验通过 {@link ProcessBuilder} 参数数组（清空环境变量仅保留最小 PATH、{@link Semaphore}(2) 限流、5s 硬超时强杀）
 *    调用本机 {@code tsc --noEmit} 配合只读最小 {@code ambient.d.ts} 与隔离 {@code tsconfig.json}（{@code "types": []}），
 *    不可用时优雅返回 {@code skipped=true, skipReason="tsc_not_available"} 绝不抛 500。
 */
@Service
public class CodeVerificationService {

    private static final Logger log = LoggerFactory.getLogger(CodeVerificationService.class);

    /** 单次校验源码 UTF-8 字节上限：64 KB */
    public static final int MAX_SOURCE_BYTES = 64 * 1024;

    private static final long TSC_TIMEOUT_SECONDS = 5L;
    private static final int TSC_MAX_CONCURRENCY = 2;
    private static final int MAX_TSC_OUTPUT_BYTES = 512 * 1024;

    /** Java 文件名严格白名单：仅字母/下划线开头，后接字母/数字/下划线，以 .java 结尾 */
    static final Pattern JAVA_FILENAME_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*\\.java$");
    private static final Pattern JAVA_IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    /** TS/TSX/JS/JSX 文件名严格白名单（防路径穿越与参数注入） */
    static final Pattern TS_FILENAME_PATTERN = Pattern.compile(
            "^[A-Za-z_][A-Za-z0-9_-]*(?:\\.[A-Za-z0-9_-]+)?\\.(?:ts|tsx|js|jsx)$");

    /** 允许前端传入形如 src/components/App.tsx 的只读展示路径（禁止 ..、空段、特殊字符），落盘仅取白名单基名 */
    private static final Pattern SAFE_SUBDIR_SEGMENT_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");

    /** Markdown 围栏起始行正则（单行匹配，无回溯风险） */
    private static final Pattern FENCE_OPEN_PATTERN = Pattern.compile("^\\s*(`{3,}|~{3,})\\s*([^\\s`~]*).*$");

    /** 去注释/去字面量后的 Java 高危 API 与注解处理器劫持标记 */
    private static final Pattern PATTERN_RUNTIME_EXEC = Pattern.compile(
            "\\bRuntime\\s*\\.\\s*getRuntime\\s*\\(\\s*\\)\\s*\\.\\s*exec\\b");
    private static final Pattern PATTERN_PROCESS_BUILDER = Pattern.compile("\\bProcessBuilder\\b");
    private static final Pattern PATTERN_SYSTEM_LOAD = Pattern.compile("\\bSystem\\s*\\.\\s*load(?:Library)?\\s*\\(");
    private static final Pattern PATTERN_ANNOTATION_PROCESSOR_CODE = Pattern.compile(
            "\\bjavax\\.annotation\\.processing\\.(?:AbstractProcessor|Processor)\\b"
                    + "|\\bextends\\s+AbstractProcessor\\b"
                    + "|@SupportedAnnotationTypes\\b");
    private static final Pattern PATTERN_ANNOTATION_PROCESSOR_SERVICE = Pattern.compile(
            "META-INF/services/javax\\.annotation\\.processing\\.Processor");

    /** javac 英文/中文诊断抽取模式（优先 Locale.ROOT 英文包，同时兼容中文宿主 Locale 回退） */
    private static final Pattern JAVAC_DOESNT_EXIST_PKG = Pattern.compile(
            "(?:package\\s+([A-Za-z0-9_$.]+)\\s+does not exist|程序包\\s*([A-Za-z0-9_$.]+)\\s*不存在)");
    private static final Pattern JAVAC_SYMBOL_PATTERN = Pattern.compile(
            "(?:symbol:\\s+(class|interface|variable|method|package|constructor)\\s+([A-Za-z0-9_$.<>]+)"
                    + "|符号:\\s*(类|接口|变量|方法|程序包|构造器)\\s+([A-Za-z0-9_$.<>]+))");
    private static final Pattern JAVAC_LOCATION_CLASS_PATTERN = Pattern.compile(
            "(?:location:\\s+(?:class|interface)\\s+([A-Za-z0-9_$.]+)"
                    + "|位置:\\s*(?:类|接口)\\s+([A-Za-z0-9_$.]+))");

    /** tsc --pretty false 诊断行正则 */
    private static final Pattern TSC_FILE_DIAG_PATTERN = Pattern.compile(
            "^(.+?)\\((\\d+),(\\d+)\\):\\s+(error|warning|message)\\s+(TS\\d+):\\s+(.*)$");
    private static final Pattern TSC_GLOBAL_DIAG_PATTERN = Pattern.compile(
            "^(error|warning|message)\\s+(TS\\d+):\\s+(.*)$");

    /** 常见 Java / Android / Spring 外部生态包前缀（缺包时归入 externalDependencyNotes 而非误报编译失败） */
    private static final List<String> EXTERNAL_PACKAGE_PREFIXES = List.of(
            "androidx.",
            "android.",
            "org.springframework.",
            "dagger.",
            "io.reactivex.",
            "kotlinx.",
            "kotlin.",
            "retrofit2.",
            "okhttp3.",
            "javax.inject.",
            "jakarta.",
            "javax.persistence.",
            "javax.servlet.",
            "javax.validation.",
            "javax.ws.",
            "org.junit.",
            "junit.",
            "org.mockito.",
            "org.assertj.",
            "org.hamcrest.",
            "com.google.",
            "com.squareup.",
            "com.fasterxml.jackson.",
            "org.slf4j.",
            "lombok.",
            "reactor.",
            "io.netty.",
            "org.apache.",
            "com.baomidou.",
            "com.github.",
            "io.jsonwebtoken.",
            "org.hibernate.",
            "org.mapstruct.",
            "io.micrometer.",
            "org.jetbrains."
    );

    /** 短代码片段省略 import 时常见的外部框架类型名 */
    private static final Set<String> WELL_KNOWN_EXTERNAL_TYPES = Set.of(
            // Android / Jetpack
            "ViewModel", "AndroidViewModel", "LiveData", "MutableLiveData", "MediatorLiveData",
            "LifecycleOwner", "Observer", "ViewModelProvider", "AppCompatActivity", "Fragment",
            "Activity", "Application", "Context", "Bundle", "Intent", "Handler", "Looper", "Log",
            "NonNull", "Nullable", "MainThread", "WorkerThread",
            // Room
            "Dao", "Database", "Entity", "PrimaryKey", "ColumnInfo", "ForeignKey", "Index",
            "Embedded", "Relation", "Query", "Insert", "Update", "Delete", "Upsert", "Transaction",
            "TypeConverter", "TypeConverters", "Room", "RoomDatabase", "Migration",
            "SupportSQLiteDatabase", "OnConflictStrategy",
            // Hilt / Dagger
            "HiltViewModel", "AndroidEntryPoint", "Inject", "Singleton", "Module", "Provides",
            "Binds", "InstallIn", "SingletonComponent", "ApplicationContext", "ActivityContext",
            // Retrofit / OkHttp
            "Retrofit", "Call", "Response", "Converter", "GET", "POST", "PUT", "DELETE", "PATCH",
            "Path", "QueryMap", "Body", "Header", "Headers", "Multipart", "Part",
            "OkHttpClient", "Interceptor", "Chain", "Request", "RequestBody", "ResponseBody",
            "MultipartBody", "HttpLoggingInterceptor",
            // Spring / Reactor / Lombok
            "RestController", "Controller", "Service", "Repository", "Component", "Configuration",
            "Bean", "Autowired", "Value", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping",
            "PatchMapping", "RequestMapping", "PathVariable", "RequestParam",
            "ResponseEntity", "HttpStatus", "Mono", "Flux", "Schedulers", "Data", "Builder",
            "Slf4j", "RequiredArgsConstructor", "AllArgsConstructor", "NoArgsConstructor",
            // RxJava
            "Observable", "Flowable", "Single", "Completable", "Maybe", "Disposable",
            // Testing
            "Test", "Before", "BeforeEach", "After", "AfterEach", "RunWith", "Rule", "Mock",
            "Captor", "ArgumentCaptor", "MockitoJUnitRunner", "MockitoAnnotations",
            "InstantTaskExecutorRule"
    );

    /** 短代码片段常见外部静态常量/工具标识符 */
    private static final Set<String> WELL_KNOWN_EXTERNAL_IDENTIFIERS = Set.of(
            "R", "BuildConfig", "Log", "Looper", "OnConflictStrategy", "Room", "ViewModelProvider",
            "MockitoAnnotations", "HttpLoggingInterceptor"
    );

    /** TS/TSX 临时只读 ambient.d.ts：声明常见外部前端/RN 模块与基础全局符号，避免缺 node_modules 误报 */
    private static final String MINIMAL_AMBIENT_D_TS = """
            // 自动生成的只读最小环境声明（仅用于零外网静态类型检查）
            declare function require(path: string): any;
            declare const __DEV__: boolean;
            declare const global: any;

            declare module "lucide-react";
            declare module "react-icons/*";

            declare module "react/jsx-runtime" {
              export const Fragment: any;
              export function jsx(type: any, props: any, key?: any): any;
              export function jsxs(type: any, props: any, key?: any): any;
              export namespace JSX {
                interface IntrinsicElements {
                  [elemName: string]: any;
                }
                type Element = any;
              }
            }

            declare module "react" {
              export type ReactNode = any;
              export type ReactElement<P = any, T = any> = any;
              export type ReactPortal = any;
              export type ComponentType<P = {}> = ((props: P) => ReactNode) | (new (props: P) => any);
              export type PropsWithChildren<P = unknown> = P & { children?: ReactNode };
              export type FC<P = {}> = (props: PropsWithChildren<P>) => ReactNode;
              export type FunctionComponent<P = {}> = FC<P>;
              export type CSSProperties = Record<string, any>;
              export type Key = string | number | bigint;
              export type Dispatch<A> = (value: A) => void;
              export type SetStateAction<S> = S | ((prevState: S) => S);
              export type MutableRefObject<T> = { current: T };
              export type RefObject<T> = { readonly current: T | null };
              export type SyntheticEvent<T = Element> = {
                currentTarget: T;
                target: any;
                preventDefault(): void;
                stopPropagation(): void;
              };
              export type ChangeEvent<T = Element> = SyntheticEvent<T> & {
                target: T & { value: string; checked?: boolean; files?: FileList | null };
              };
              export type FormEvent<T = Element> = SyntheticEvent<T>;
              export type MouseEvent<T = Element> = SyntheticEvent<T> & { clientX: number; clientY: number };
              export type KeyboardEvent<T = Element> = SyntheticEvent<T> & { key: string; code: string };
              export type HTMLAttributes<T = HTMLElement> = Record<string, any>;
              export type InputHTMLAttributes<T = HTMLInputElement> = Record<string, any>;
              export type ButtonHTMLAttributes<T = HTMLButtonElement> = Record<string, any>;
              export interface Context<T> {
                Provider: any;
                Consumer: any;
                displayName?: string;
              }
              export function useState<S>(initialState: S | (() => S)): [S, Dispatch<SetStateAction<S>>];
              export function useState<S = undefined>(): [S | undefined, Dispatch<SetStateAction<S | undefined>>];
              export function useEffect(effect: () => void | (() => void), deps?: readonly any[]): void;
              export function useLayoutEffect(effect: () => void | (() => void), deps?: readonly any[]): void;
              export function useCallback<T extends (...args: any[]) => any>(callback: T, deps: readonly any[]): T;
              export function useMemo<T>(factory: () => T, deps: readonly any[]): T;
              export function useRef<T>(initialValue: T): MutableRefObject<T>;
              export function useRef<T>(initialValue: T | null): RefObject<T>;
              export function useRef<T = undefined>(): MutableRefObject<T | undefined>;
              export function useReducer<R extends (state: any, action: any) => any>(
                reducer: R,
                initialState: any,
                init?: any
              ): [any, Dispatch<any>];
              export function useContext<T>(context: Context<T>): T;
              export function createContext<T>(defaultValue: T): Context<T>;
              export function useId(): string;
              export function useTransition(): [boolean, (callback: () => void) => void];
              export function useDeferredValue<T>(value: T): T;
              export function useSyncExternalStore<T>(
                subscribe: (onStoreChange: () => void) => () => void,
                getSnapshot: () => T,
                getServerSnapshot?: () => T
              ): T;
              export function useImperativeHandle<T>(ref: any, init: () => T, deps?: readonly any[]): void;
              export function startTransition(scope: () => void): void;
              export function forwardRef<T, P = {}>(render: (props: P, ref: any) => ReactNode): any;
              export function memo<T>(component: T, propsAreEqual?: (prev: any, next: any) => boolean): T;
              export function lazy<T extends ComponentType<any>>(factory: () => Promise<{ default: T }>): T;
              export function createElement(type: any, props?: any, ...children: any[]): ReactElement;
              export function cloneElement(element: any, props?: any, ...children: any[]): ReactElement;
              export const Suspense: any;
              export const Fragment: any;
              export const StrictMode: any;
              export class Component<P = {}, S = {}> {
                props: P;
                state: S;
                constructor(props: P);
                setState(state: Partial<S> | ((prev: S) => Partial<S>), callback?: () => void): void;
                render(): ReactNode;
              }
              const React: any;
              export default React;
            }

            declare module "react-dom" {
              export function createPortal(children: any, container: Element | DocumentFragment, key?: string | null): any;
              export function flushSync<R>(fn: () => R): R;
              const ReactDOM: any;
              export default ReactDOM;
            }

            declare module "react-dom/client" {
              export interface Root {
                render(children: any): void;
                unmount(): void;
              }
              export function createRoot(container: Element | DocumentFragment, options?: any): Root;
              export function hydrateRoot(container: Element | Document, initialChildren: any, options?: any): Root;
            }

            declare module "react-native" {
              export const View: any;
              export const Text: any;
              export const Image: any;
              export const ImageBackground: any;
              export const TextInput: any;
              export const ScrollView: any;
              export const FlatList: any;
              export const SectionList: any;
              export const VirtualizedList: any;
              export const TouchableOpacity: any;
              export const TouchableHighlight: any;
              export const TouchableWithoutFeedback: any;
              export const Pressable: any;
              export const Button: any;
              export const Switch: any;
              export const Modal: any;
              export const SafeAreaView: any;
              export const ActivityIndicator: any;
              export const StatusBar: any;
              export const KeyboardAvoidingView: any;
              export const RefreshControl: any;
              export const Animated: any;
              export const Easing: any;
              export const StyleSheet: {
                create<T extends Record<string, any>>(styles: T): T;
                flatten: any;
                compose: any;
                hairlineWidth: number;
                absoluteFill: any;
                absoluteFillObject: Record<string, any>;
              };
              export const Platform: {
                OS: "ios" | "android" | "web" | "windows" | "macos";
                Version: number | string;
                isPad?: boolean;
                select<T>(specifics: Record<string, T>): T;
              };
              export const Dimensions: {
                get(dim: "window" | "screen"): { width: number; height: number; scale: number; fontScale: number };
                addEventListener(type: string, handler: (...args: any[]) => void): { remove(): void };
              };
              export const Alert: { alert(title: string, message?: string, buttons?: any[], options?: any): void };
              export const Linking: any;
              export const AppState: any;
              export type AppStateStatus = "active" | "background" | "inactive" | "unknown" | "extension";
              export type ColorSchemeName = "light" | "dark" | null | undefined;
              export type ScaledSize = { width: number; height: number; scale: number; fontScale: number };
              export type EmitterSubscription = { remove(): void };
              export type NativeEventSubscription = { remove(): void };
              export const Keyboard: any;
              export type KeyboardEvent = any;
              export const PixelRatio: any;
              export const LayoutAnimation: any;
              export const InteractionManager: any;
              export const AccessibilityInfo: any;
              export const BackHandler: any;
              export const Appearance: any;
              export const PanResponder: any;
              export const Share: any;
              export const Vibration: any;
              export const NativeModules: Record<string, any>;
              export const NativeEventEmitter: any;
              export const TurboModuleRegistry: {
                get<T = any>(name: string): T | null;
                getEnforcing<T = any>(name: string): T;
              };
              export interface TurboModule {
                getConstants?: () => Record<string, any>;
              }
              export function useWindowDimensions(): { width: number; height: number; scale: number; fontScale: number };
              export function useColorScheme(): "light" | "dark" | null | undefined;
              export type ViewStyle = Record<string, any>;
              export type TextStyle = Record<string, any>;
              export type ImageStyle = Record<string, any>;
              export type FlexStyle = Record<string, any>;
              export type ColorValue = string;
              export type DimensionValue = number | string | null | undefined;
              export type StyleProp<T> = T | readonly StyleProp<T>[] | false | null | undefined;
              export type ListRenderItemInfo<T> = { item: T; index: number; separators: any };
              export type ListRenderItem<T> = (info: ListRenderItemInfo<T>) => any;
              export type NativeSyntheticEvent<T> = { nativeEvent: T; preventDefault(): void; stopPropagation(): void };
              export type LayoutChangeEvent = NativeSyntheticEvent<{ layout: { x: number; y: number; width: number; height: number } }>;
              export type GestureResponderEvent = NativeSyntheticEvent<any>;
            }
            """;

    private final String configuredTscBin;
    private final List<Path> fallbackTscPaths;
    private final boolean searchSystemPath;
    private final Semaphore tscSemaphore = new Semaphore(TSC_MAX_CONCURRENCY, true);

    @Autowired
    public CodeVerificationService(@Value("${app.sandbox.tsc-bin:}") String configuredTscBin) {
        this(configuredTscBin, defaultTscCandidatePaths(), true);
    }

    /**
     * 仅供单元测试显式控制多路径探测与不可用降级场景的包级构造器
     */
    CodeVerificationService(String configuredTscBin, List<Path> fallbackTscPaths, boolean searchSystemPath) {
        this.configuredTscBin = configuredTscBin != null ? configuredTscBin.trim() : "";
        this.fallbackTscPaths = fallbackTscPaths != null ? List.copyOf(fallbackTscPaths) : List.of();
        this.searchSystemPath = searchSystemPath;
    }

    private static List<Path> defaultTscCandidatePaths() {
        return List.of(
                Path.of("..", "frontend", "node_modules", "typescript", "bin", "tsc"),
                Path.of("frontend", "node_modules", "typescript", "bin", "tsc")
        );
    }

    /**
     * 非阻塞受控静态代码校验入口。
     * 所有同步解析、编译、临时文件 IO 与外部 tsc 子进程均切入 {@link Schedulers#boundedElastic()} 执行。
     */
    public Mono<CodeVerifyResponse> verify(CodeVerifyRequest request) {
        PreparedInput prepared;
        try {
            prepared = prepareInput(request);
        } catch (IllegalArgumentException e) {
            return Mono.error(e);
        }

        return Mono.fromCallable(() -> executeVerificationSync(prepared))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private CodeVerifyResponse executeVerificationSync(PreparedInput input) {
        long startNanos = System.nanoTime();
        return switch (input.language()) {
            case "java" -> verifyJava(input.sourceCode(), input.filename(), startNanos);
            case "typescript", "tsx", "javascript", "jsx" ->
                    verifyTypeScript(input.sourceCode(), input.language(), input.filename(), startNanos);
            default -> CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("unsupported_language")
                    .language(input.language())
                    .checker("none")
                    .diagnostics(List.of())
                    .warnings(List.of("当前静态校验仅支持 Java / Android / TypeScript / TSX / React Native / JavaScript"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        };
    }

    // ==================== 1. 输入预处理与白名单校验 ====================

    PreparedInput prepareInput(CodeVerifyRequest request) {
        if (request == null || request.getCode() == null || request.getCode().isBlank()) {
            throw new IllegalArgumentException("待校验代码不能为空");
        }
        String rawInput = request.getCode();
        int rawBytes = rawInput.getBytes(StandardCharsets.UTF_8).length;
        if (rawBytes > MAX_SOURCE_BYTES) {
            throw new IllegalArgumentException(
                    "待校验源码大小超出上限（最大允许 64 KB，当前 " + rawBytes + " 字节）");
        }

        String rawFilename = request.getFilename() != null ? request.getFilename().trim() : "";
        if (rawFilename.isEmpty()) {
            rawFilename = null;
        }

        String requestedLang = normalizeLanguage(request.getLanguage());
        if (requestedLang == null && rawFilename != null) {
            requestedLang = inferLanguageFromFilename(rawFilename);
        }

        // 支持直接传纯代码或 Markdown（自动提取首个匹配语言的围栏代码块）
        ExtractedCode extracted = extractCodeFromMarkdownOrRaw(rawInput, requestedLang);
        String effectiveLang = requestedLang != null ? requestedLang : extracted.inferredLanguage();
        if (effectiveLang == null || effectiveLang.isBlank()) {
            throw new IllegalArgumentException("请指定待校验代码的编程语言");
        }

        // 若请求 language 为通用 typescript/javascript，但 Markdown 围栏显式标注 tsx/jsx/react-native，则升级为对应 JSX 模式
        if ("typescript".equals(effectiveLang) && "tsx".equals(extracted.inferredLanguage())) {
            effectiveLang = "tsx";
        } else if ("javascript".equals(effectiveLang) && "jsx".equals(extracted.inferredLanguage())) {
            effectiveLang = "jsx";
        }

        String sourceCode = extracted.code();
        if (sourceCode == null || sourceCode.isBlank()) {
            throw new IllegalArgumentException("未能提取到有效的待校验代码内容");
        }
        if (sourceCode.getBytes(StandardCharsets.UTF_8).length > MAX_SOURCE_BYTES) {
            throw new IllegalArgumentException("待校验源码大小超出 64 KB 上限");
        }

        // 显式传入的 filename 必须严格匹配白名单正则，杜绝路径穿越与参数注入（仅支持落盘白名单基名）
        String safeFilename = null;
        if (rawFilename != null) {
            safeFilename = sanitizeAndValidateFilename(rawFilename, effectiveLang);
        }

        return new PreparedInput(sourceCode, effectiveLang, safeFilename);
    }

    private String sanitizeAndValidateFilename(String filename, String language) {
        if (filename.contains("..")
                || filename.contains("\\")
                || filename.startsWith("/")
                || filename.startsWith("-")
                || filename.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法文件名：禁止包含路径穿越或非法前缀字符");
        }
        String basename = filename;
        if (filename.contains("/")) {
            String[] segments = filename.split("/", -1);
            for (int i = 0; i < segments.length - 1; i++) {
                if (!SAFE_SUBDIR_SEGMENT_PATTERN.matcher(segments[i]).matches()) {
                    throw new IllegalArgumentException("非法文件名路径段：" + filename);
                }
            }
            basename = segments[segments.length - 1];
        }
        if ("java".equals(language)) {
            if (!JAVA_FILENAME_PATTERN.matcher(basename).matches()) {
                throw new IllegalArgumentException(
                        "非法 Java 文件名：" + filename + "（仅允许 ^[A-Za-z_][A-Za-z0-9_]*\\.java$）");
            }
        } else if (isJsTsLanguage(language)) {
            if (!TS_FILENAME_PATTERN.matcher(basename).matches()) {
                throw new IllegalArgumentException(
                        "非法 TypeScript/JavaScript 文件名：" + filename + "（仅允许安全文件名与 .ts/.tsx/.js/.jsx 扩展名）");
            }
        }
        return basename;
    }

    static String normalizeLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "java", "android", "android-java" -> "java";
            case "ts", "typescript" -> "typescript";
            case "tsx", "react", "react-ts", "react-native", "reactnative", "rn" -> "tsx";
            case "js", "javascript" -> "javascript";
            case "jsx", "react-js" -> "jsx";
            default -> lower;
        };
    }

    private static String inferLanguageFromFilename(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".java")) {
            return "java";
        }
        if (lower.endsWith(".tsx")) {
            return "tsx";
        }
        if (lower.endsWith(".ts")) {
            return "typescript";
        }
        if (lower.endsWith(".jsx")) {
            return "jsx";
        }
        if (lower.endsWith(".js")) {
            return "javascript";
        }
        return null;
    }

    private static boolean isJsTsLanguage(String lang) {
        return "typescript".equals(lang) || "tsx".equals(lang) || "javascript".equals(lang) || "jsx".equals(lang);
    }

    private static boolean isLanguageFamilyMatch(String requestedLang, String blockLang) {
        if (requestedLang == null || blockLang == null) {
            return false;
        }
        if (requestedLang.equals(blockLang)) {
            return true;
        }
        if ("java".equals(requestedLang)) {
            return "java".equals(blockLang);
        }
        if (isJsTsLanguage(requestedLang)) {
            return isJsTsLanguage(blockLang);
        }
        return false;
    }

    /**
     * 线性扫描提取 Markdown 围栏代码块（O(N)，无 ReDoS 风险）。
     * 若输入不包含 Markdown 围栏则原样按纯代码处理。
     */
    static ExtractedCode extractCodeFromMarkdownOrRaw(String rawInput, String requestedLang) {
        String normalizedLineEndings = rawInput.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalizedLineEndings.split("\n", -1);

        List<FencedBlock> blocks = new ArrayList<>();
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        String currentTag = null;
        StringBuilder currentBody = new StringBuilder();

        for (String line : lines) {
            if (!inFence) {
                Matcher open = FENCE_OPEN_PATTERN.matcher(line);
                if (open.matches()) {
                    String marker = open.group(1);
                    inFence = true;
                    fenceChar = marker.charAt(0);
                    fenceLen = marker.length();
                    currentTag = normalizeLanguage(open.group(2));
                    currentBody.setLength(0);
                }
            } else {
                String trimmed = line.trim();
                if (isMatchingClosingFence(trimmed, fenceChar, fenceLen)) {
                    blocks.add(new FencedBlock(currentTag, currentBody.toString()));
                    inFence = false;
                    currentTag = null;
                    currentBody.setLength(0);
                } else {
                    if (currentBody.length() > 0) {
                        currentBody.append('\n');
                    }
                    currentBody.append(line);
                }
            }
        }
        // 兼容末尾未闭合围栏，保留已提取内容交由编译器报告语法问题
        if (inFence && currentBody.length() > 0) {
            blocks.add(new FencedBlock(currentTag, currentBody.toString()));
        }

        if (blocks.isEmpty()) {
            return new ExtractedCode(normalizedLineEndings, requestedLang);
        }

        if (requestedLang != null) {
            // 1. 优先精确匹配目标语言
            for (FencedBlock block : blocks) {
                if (requestedLang.equals(block.language()) && !block.content().isBlank()) {
                    return new ExtractedCode(block.content(), block.language());
                }
            }
            // 2. 其次匹配同语言家族（如 requested=tsx 命中 ts，或 requested=typescript 命中 tsx）
            for (FencedBlock block : blocks) {
                if (isLanguageFamilyMatch(requestedLang, block.language()) && !block.content().isBlank()) {
                    return new ExtractedCode(block.content(), block.language());
                }
            }
            // 3. 回退首个无标签非空代码块
            for (FencedBlock block : blocks) {
                if (block.language() == null && !block.content().isBlank()) {
                    return new ExtractedCode(block.content(), requestedLang);
                }
            }
        }

        // 未指定语言或无精确标签匹配时，回退首个非空代码块
        for (FencedBlock block : blocks) {
            if (!block.content().isBlank()) {
                return new ExtractedCode(block.content(), block.language() != null ? block.language() : requestedLang);
            }
        }
        return new ExtractedCode(normalizedLineEndings, requestedLang);
    }

    private static boolean isMatchingClosingFence(String trimmedLine, char fenceChar, int minLen) {
        if (trimmedLine.length() < minLen) {
            return false;
        }
        for (int i = 0; i < trimmedLine.length(); i++) {
            if (trimmedLine.charAt(i) != fenceChar) {
                return false;
            }
        }
        return true;
    }

    // ==================== 2. Java / Android 零 RCE 校验器 ====================

    private CodeVerifyResponse verifyJava(String sourceCode, String explicitFilename, long startNanos) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> externalNotes = new ArrayList<>();

        String fallbackDisplayFile = explicitFilename != null ? explicitFilename : "VerifyTarget.java";

        // 2.1 去注释高危禁词与注解处理器劫持扫描（内存完成，拦截 RCE 企图且不被注释误伤）
        List<Diagnostic> securityDiagnostics = scanJavaSecurityRisks(sourceCode, fallbackDisplayFile);
        diagnostics.addAll(securityDiagnostics);

        // 2.2 JavaParser (LanguageLevel.JAVA_17) 内存快速 AST 语法校验
        ParserConfiguration parserConfig = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17)
                .setAttributeComments(true);
        ParseResult<CompilationUnit> parseResult = new JavaParser(parserConfig).parse(sourceCode);

        if (!parseResult.isSuccessful() || !parseResult.getProblems().isEmpty() || parseResult.getResult().isEmpty()) {
            for (Problem problem : parseResult.getProblems()) {
                int line = 0;
                int col = 0;
                Optional<Range> range = problem.getLocation()
                        .flatMap(loc -> loc.toRange());
                if (range.isPresent()) {
                    line = range.get().begin.line;
                    col = range.get().begin.column;
                }
                diagnostics.add(Diagnostic.builder()
                        .file(fallbackDisplayFile)
                        .line(line)
                        .column(col)
                        .severity("error")
                        .code("SYNTAX_ERROR")
                        .message(problem.getMessage())
                        .build());
            }
            if (diagnostics.isEmpty()) {
                diagnostics.add(Diagnostic.builder()
                        .file(fallbackDisplayFile)
                        .line(0)
                        .column(0)
                        .severity("error")
                        .code("SYNTAX_ERROR")
                        .message("Java 语法解析失败")
                        .build());
            }
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(false)
                    .language("java")
                    .checker("javaparser")
                    .diagnostics(List.copyOf(diagnostics))
                    .warnings(List.copyOf(warnings))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        }

        CompilationUnit cu = parseResult.getResult().get();
        JavaAstContext astContext = analyzeJavaAst(cu);

        // 2.3 调用宿主机 JDK ToolProvider.getSystemJavaCompiler() 执行受控静态编译检查
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            if (!diagnostics.isEmpty()) {
                return CodeVerifyResponse.builder()
                        .verified(false)
                        .skipped(false)
                        .language("java")
                        .checker("javaparser")
                        .diagnostics(List.copyOf(diagnostics))
                        .warnings(List.of("当前运行环境为 JRE（缺少 javac），仅完成了 JavaParser AST 与安全扫描"))
                        .externalDependencyNotes(List.of())
                        .durationMs(elapsedMillis(startNanos))
                        .build();
            }
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("javac_not_available")
                    .language("java")
                    .checker("javaparser")
                    .diagnostics(List.of())
                    .warnings(List.of("当前运行环境未检测到 JDK javac 编译器，无法执行完整类型检查"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        }

        Path tempDir = null;
        StandardJavaFileManager fileManager = null;
        try {
            tempDir = Files.createTempDirectory("devknowledge-verify-java-").toRealPath();
            Path srcDir = tempDir.resolve("src");
            Path outDir = tempDir.resolve("out");
            Files.createDirectories(srcDir);
            Files.createDirectories(outDir);

            List<Path> writtenFiles = materializeJavaSourceFiles(sourceCode, cu, explicitFilename, srcDir);

            DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
            fileManager = compiler.getStandardFileManager(collector, Locale.ROOT, StandardCharsets.UTF_8);
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(writtenFiles);

            // 严格强制 -proc:none -implicit:none -classpath "" -sourcepath "" -d <tmpOut>，封死 AP RCE 与宿主类泄露
            List<String> javacOptions = buildJavacOptions(outDir);
            JavaCompiler.CompilationTask task = compiler.getTask(
                    null, fileManager, collector, javacOptions, null, units);
            boolean compiledCleanly = Boolean.TRUE.equals(task.call());

            Set<String> seenExternalNotes = new LinkedHashSet<>();
            for (javax.tools.Diagnostic<? extends JavaFileObject> d : collector.getDiagnostics()) {
                String code = d.getCode() != null ? d.getCode() : "JAVAC_DIAGNOSTIC";
                String message = d.getMessage(Locale.ROOT);
                if (message == null) {
                    message = "";
                }
                String displayFile = extractSafeFileBasename(
                        d.getSource() != null ? d.getSource().getName() : null,
                        fallbackDisplayFile);
                int line = d.getLineNumber() > 0 ? (int) d.getLineNumber() : 0;
                int column = d.getColumnNumber() > 0 ? (int) d.getColumnNumber() : 0;

                if (d.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                    if (isExternalJavaDependencyDiagnostic(code, message, line, astContext)) {
                        String note = formatExternalNote(displayFile, line, code, message);
                        if (seenExternalNotes.add(note)) {
                            externalNotes.add(note);
                        }
                    } else {
                        diagnostics.add(Diagnostic.builder()
                                .file(displayFile)
                                .line(line)
                                .column(column)
                                .severity("error")
                                .code(code)
                                .message(compactSingleLine(message))
                                .build());
                    }
                } else if (d.getKind() == javax.tools.Diagnostic.Kind.WARNING
                        || d.getKind() == javax.tools.Diagnostic.Kind.MANDATORY_WARNING) {
                    warnings.add(displayFile + ":" + line + " [" + code + "] " + compactSingleLine(message));
                }
            }

            if (!compiledCleanly && diagnostics.isEmpty() && externalNotes.isEmpty()) {
                diagnostics.add(Diagnostic.builder()
                        .file(fallbackDisplayFile)
                        .line(0)
                        .column(0)
                        .severity("error")
                        .code("JAVAC_FAILED")
                        .message("Java 静态编译未通过")
                        .build());
            }

            boolean hasError = diagnostics.stream().anyMatch(diag -> "error".equals(diag.getSeverity()));
            return CodeVerifyResponse.builder()
                    .verified(!hasError)
                    .skipped(false)
                    .language("java")
                    .checker("javac")
                    .diagnostics(List.copyOf(diagnostics))
                    .warnings(List.copyOf(warnings))
                    .externalDependencyNotes(List.copyOf(externalNotes))
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        } catch (IOException e) {
            log.warn("Java 沙箱临时目录操作异常: {}", e.getMessage());
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("sandbox_io_error")
                    .language("java")
                    .checker("javac")
                    .diagnostics(List.copyOf(diagnostics))
                    .warnings(List.of("沙箱临时目录初始化失败，已跳过本次编译检查"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        } finally {
            closeQuietly(fileManager);
            deleteRecursivelyQuietly(tempDir);
        }
    }

    /**
     * 构造受控 javac 参数列表（包级可见供单测断言 -proc:none / -implicit:none / -classpath "" 红线）
     */
    static List<String> buildJavacOptions(Path outDir) {
        return List.of(
                "-proc:none",
                "-implicit:none",
                "-classpath", "",
                "-sourcepath", "",
                "-encoding", "UTF-8",
                "-d", outDir.toAbsolutePath().toString()
        );
    }

    /**
     * 将源码写入隔离 srcDir。
     * 当未显式指定 filename 且单份代码段包含多个 top-level public 类型（常见于教程/Demo 代码块）时，
     * 按原行号对齐拆分到各自 {@code <TypeName>.java} 文件一同编译，既保留精确行号又避免假阳性文件名冲突。
     */
    private List<Path> materializeJavaSourceFiles(
            String sourceCode,
            CompilationUnit cu,
            String explicitFilename,
            Path srcDir) throws IOException {
        List<TypeDeclaration<?>> publicTypes = cu.getTypes().stream()
                .filter(TypeDeclaration::isPublic)
                .toList();

        if (explicitFilename != null || publicTypes.size() <= 1) {
            String targetName = resolveSingleJavaFilename(explicitFilename, publicTypes);
            Path targetPath = resolveStrictChildPath(srcDir, targetName, JAVA_FILENAME_PATTERN);
            Files.writeString(targetPath, sourceCode, StandardCharsets.UTF_8);
            return List.of(targetPath);
        }

        // 多 public 顶层类型拆分：保留统一 package/imports 头部，并通过空行填充维持每个类型的原始行号
        String[] lines = sourceCode.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        int firstTypeLine = cu.getTypes().stream()
                .map(t -> t.getBegin().map(p -> p.line).orElse(1))
                .min(Integer::compareTo)
                .orElse(1);
        int headerLineCount = Math.max(0, firstTypeLine - 1);
        StringBuilder headerBuilder = new StringBuilder();
        for (int i = 0; i < headerLineCount && i < lines.length; i++) {
            headerBuilder.append(lines[i]).append('\n');
        }
        String sharedHeader = headerBuilder.toString();

        List<Path> writtenFiles = new ArrayList<>();
        Set<String> usedNames = new HashSet<>();
        boolean nonPublicAttached = false;
        List<TypeDeclaration<?>> nonPublicTypes = cu.getTypes().stream()
                .filter(t -> !t.isPublic())
                .toList();

        for (TypeDeclaration<?> pubType : publicTypes) {
            String typeName = pubType.getNameAsString();
            if (!JAVA_IDENTIFIER_PATTERN.matcher(typeName).matches() || !usedNames.add(typeName)) {
                // 存在非法或重名类型时回退单文件，由 javac 报出精确错误
                String fallbackName = "VerifyTarget.java";
                Path fallbackPath = resolveStrictChildPath(srcDir, fallbackName, JAVA_FILENAME_PATTERN);
                Files.writeString(fallbackPath, sourceCode, StandardCharsets.UTF_8);
                return List.of(fallbackPath);
            }

            Optional<Range> rangeOpt = pubType.getRange();
            if (rangeOpt.isEmpty()) {
                continue;
            }
            Range range = rangeOpt.get();
            int startLine = Math.max(headerLineCount + 1, range.begin.line);
            int endLine = Math.min(lines.length, range.end.line);

            StringBuilder content = new StringBuilder(sharedHeader);
            int padLines = Math.max(0, startLine - 1 - headerLineCount);
            for (int p = 0; p < padLines; p++) {
                content.append('\n');
            }
            for (int ln = startLine; ln <= endLine; ln++) {
                content.append(lines[ln - 1]).append('\n');
            }
            if (!nonPublicAttached && !nonPublicTypes.isEmpty()) {
                nonPublicAttached = true;
                for (TypeDeclaration<?> helper : nonPublicTypes) {
                    helper.getRange().ifPresent(hr -> {
                        int hs = Math.max(1, hr.begin.line);
                        int he = Math.min(lines.length, hr.end.line);
                        content.append('\n');
                        for (int ln = hs; ln <= he; ln++) {
                            content.append(lines[ln - 1]).append('\n');
                        }
                    });
                }
            }

            Path filePath = resolveStrictChildPath(srcDir, typeName + ".java", JAVA_FILENAME_PATTERN);
            Files.writeString(filePath, content.toString(), StandardCharsets.UTF_8);
            writtenFiles.add(filePath);
        }

        if (writtenFiles.isEmpty()) {
            Path fallbackPath = resolveStrictChildPath(srcDir, "VerifyTarget.java", JAVA_FILENAME_PATTERN);
            Files.writeString(fallbackPath, sourceCode, StandardCharsets.UTF_8);
            return List.of(fallbackPath);
        }
        return writtenFiles;
    }

    private String resolveSingleJavaFilename(String explicitFilename, List<TypeDeclaration<?>> publicTypes) {
        if (explicitFilename != null) {
            return explicitFilename;
        }
        if (publicTypes.size() == 1) {
            String name = publicTypes.get(0).getNameAsString();
            if (JAVA_IDENTIFIER_PATTERN.matcher(name).matches()) {
                return name + ".java";
            }
        }
        return "VerifyTarget.java";
    }

    /**
     * 去注释高危禁词扫描（保留原始行列号，注释中的示例代码不会产生误报）
     */
    static List<Diagnostic> scanJavaSecurityRisks(String sourceCode, String displayFile) {
        String normalized = sourceCode.replace("\r\n", "\n").replace("\r", "\n");
        String noComments = stripJavaComments(normalized, false);
        String noCommentsNoLiterals = stripJavaComments(normalized, true);

        List<Diagnostic> findings = new ArrayList<>();
        collectSecurityMatches(
                noCommentsNoLiterals, PATTERN_RUNTIME_EXEC, displayFile,
                "SECURITY_FORBIDDEN_API",
                "检测到高危系统命令执行调用 Runtime.getRuntime().exec()，安全沙箱已拦截",
                findings);
        collectSecurityMatches(
                noCommentsNoLiterals, PATTERN_PROCESS_BUILDER, displayFile,
                "SECURITY_FORBIDDEN_API",
                "检测到高危进程构造调用 ProcessBuilder，安全沙箱已拦截",
                findings);
        collectSecurityMatches(
                noCommentsNoLiterals, PATTERN_SYSTEM_LOAD, displayFile,
                "SECURITY_FORBIDDEN_API",
                "检测到高危本地动态库加载调用 System.load/loadLibrary，安全沙箱已拦截",
                findings);
        collectSecurityMatches(
                noCommentsNoLiterals, PATTERN_ANNOTATION_PROCESSOR_CODE, displayFile,
                "SECURITY_ANNOTATION_PROCESSOR",
                "检测到注解处理器劫持风险标记（沙箱已强制启用 -proc:none 禁止执行）",
                findings);
        collectSecurityMatches(
                noComments, PATTERN_ANNOTATION_PROCESSOR_SERVICE, displayFile,
                "SECURITY_ANNOTATION_PROCESSOR",
                "检测到注解处理器 SPI 注册路径标记（META-INF/services/javax.annotation.processing.Processor）",
                findings);
        return findings;
    }

    private static void collectSecurityMatches(
            String text,
            Pattern pattern,
            String displayFile,
            String code,
            String message,
            List<Diagnostic> out) {
        Matcher matcher = pattern.matcher(text);
        if (matcher.find()) {
            int[] lc = offsetToLineColumn(text, matcher.start());
            out.add(Diagnostic.builder()
                    .file(displayFile)
                    .line(lc[0])
                    .column(lc[1])
                    .severity("error")
                    .code(code)
                    .message(message)
                    .build());
        }
    }

    /**
     * 单遍词法剥离 Java 注释（支持单行 //、块注释 /* * /、字符串、字符与 Java 17 文本块 """），
     * 精确保留换行符与字符偏移量以便反算原始行列号。
     */
    static String stripJavaComments(String src, boolean blankStringLiterals) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            char next = (i + 1 < n) ? src.charAt(i + 1) : '\0';

            // 单行注释 // ...
            if (c == '/' && next == '/') {
                out.append("  ");
                i += 2;
                while (i < n && src.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
                continue;
            }

            // 块注释 /* ... */
            if (c == '/' && next == '*') {
                out.append("  ");
                i += 2;
                while (i < n) {
                    char ch = src.charAt(i);
                    if (ch == '*' && i + 1 < n && src.charAt(i + 1) == '/') {
                        out.append("  ");
                        i += 2;
                        break;
                    }
                    out.append(ch == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }

            // Java 17 文本块 """ ... """
            if (c == '"' && i + 2 < n && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                out.append("\"\"\"");
                i += 3;
                while (i < n) {
                    char ch = src.charAt(i);
                    if (ch == '\\' && i + 1 < n) {
                        out.append(blankStringLiterals ? "  " : src.substring(i, i + 2));
                        i += 2;
                        continue;
                    }
                    if (ch == '"' && i + 2 < n && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                        out.append("\"\"\"");
                        i += 3;
                        break;
                    }
                    out.append(blankStringLiterals ? (ch == '\n' ? '\n' : ' ') : ch);
                    i++;
                }
                continue;
            }

            // 普通字符串字面量 "..."
            if (c == '"') {
                out.append('"');
                i++;
                while (i < n) {
                    char ch = src.charAt(i);
                    if (ch == '\\' && i + 1 < n) {
                        out.append(blankStringLiterals ? "  " : src.substring(i, i + 2));
                        i += 2;
                        continue;
                    }
                    if (ch == '"') {
                        out.append('"');
                        i++;
                        break;
                    }
                    if (ch == '\n') {
                        out.append('\n');
                        i++;
                        break;
                    }
                    out.append(blankStringLiterals ? ' ' : ch);
                    i++;
                }
                continue;
            }

            // 字符字面量 '...'
            if (c == '\'') {
                out.append('\'');
                i++;
                while (i < n) {
                    char ch = src.charAt(i);
                    if (ch == '\\' && i + 1 < n) {
                        out.append(blankStringLiterals ? "  " : src.substring(i, i + 2));
                        i += 2;
                        continue;
                    }
                    if (ch == '\'') {
                        out.append('\'');
                        i++;
                        break;
                    }
                    if (ch == '\n') {
                        out.append('\n');
                        i++;
                        break;
                    }
                    out.append(blankStringLiterals ? ' ' : ch);
                    i++;
                }
                continue;
            }

            out.append(c);
            i++;
        }
        return out.toString();
    }

    private JavaAstContext analyzeJavaAst(CompilationUnit cu) {
        Set<String> importedExternalSimpleNames = new HashSet<>();
        Set<String> importedExternalStaticNames = new HashSet<>();
        boolean hasExternalWildcardImport = false;
        boolean hasExternalStaticWildcardImport = false;

        for (ImportDeclaration imp : cu.getImports()) {
            String fqn = imp.getNameAsString();
            boolean isExternalPkg = isExternalPackageName(fqn);
            if (!isExternalPkg) {
                continue;
            }
            if (imp.isAsterisk()) {
                if (imp.isStatic()) {
                    hasExternalStaticWildcardImport = true;
                } else {
                    hasExternalWildcardImport = true;
                }
            } else {
                int lastDot = fqn.lastIndexOf('.');
                String simple = lastDot >= 0 ? fqn.substring(lastDot + 1) : fqn;
                if (imp.isStatic()) {
                    importedExternalStaticNames.add(simple);
                } else {
                    importedExternalSimpleNames.add(simple);
                }
            }
        }

        Set<String> classesWithExternalSupertype = new HashSet<>();
        Map<String, int[]> classLineRanges = new HashMap<>();

        for (ClassOrInterfaceDeclaration decl : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            String name = decl.getNameAsString();
            decl.getRange().ifPresent(r -> classLineRanges.put(name, new int[]{r.begin.line, r.end.line}));
            boolean hasExtSuper = hasAnyExternalType(decl.getExtendedTypes(), importedExternalSimpleNames, hasExternalWildcardImport)
                    || hasAnyExternalType(decl.getImplementedTypes(), importedExternalSimpleNames, hasExternalWildcardImport);
            if (hasExtSuper) {
                classesWithExternalSupertype.add(name);
            }
        }

        return new JavaAstContext(
                importedExternalSimpleNames,
                importedExternalStaticNames,
                hasExternalWildcardImport,
                hasExternalStaticWildcardImport,
                classesWithExternalSupertype,
                classLineRanges
        );
    }

    private boolean hasAnyExternalType(
            NodeList<ClassOrInterfaceType> types,
            Set<String> importedExternalSimpleNames,
            boolean hasExternalWildcardImport) {
        for (ClassOrInterfaceType t : types) {
            String fullName = t.getNameWithScope();
            String simpleName = t.getNameAsString();
            if (isExternalPackageName(fullName)
                    || importedExternalSimpleNames.contains(simpleName)
                    || WELL_KNOWN_EXTERNAL_TYPES.contains(simpleName)
                    || (hasExternalWildcardImport && !isJdkStandardSimpleType(simpleName))) {
                return true;
            }
            // 处理 ViewModelProvider.Factory 这种外部嵌套接口
            int dot = fullName.indexOf('.');
            if (dot > 0) {
                String outer = fullName.substring(0, dot);
                if (importedExternalSimpleNames.contains(outer) || WELL_KNOWN_EXTERNAL_TYPES.contains(outer)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isExternalJavaDependencyDiagnostic(
            String code,
            String diagnosticMessage,
            int line,
            JavaAstContext ctx) {
        // 1. 明确缺包错误：仅过滤外部库包前缀及外部嵌套类前缀（如 Request.Builder / MultipartBody.Part / ViewModelProvider.Factory）
        if ("compiler.err.doesnt.exist".equals(code)) {
            Matcher m = JAVAC_DOESNT_EXIST_PKG.matcher(diagnosticMessage);
            if (m.find()) {
                String missingPkg = m.group(1) != null ? m.group(1) : m.group(2);
                return isExternalPackageName(missingPkg)
                        || ctx.importedExternalSimpleNames().contains(missingPkg)
                        || WELL_KNOWN_EXTERNAL_TYPES.contains(missingPkg);
            }
            return false;
        }

        // 2. @Override 报错：仅当所在类继承了未解析的外部框架父类/接口时过滤，普通类 @Override 错误照常拦截
        if ("compiler.err.method.does.not.override.superclass".equals(code)) {
            return ctx.isLineInsideExternalSubtype(line);
        }

        // 3. 符号解析失败：精准识别外部包/类型/外部静态导入/外部父类成员，绝不放过本地未定义变量或语法/类型错
        if ("compiler.err.cant.resolve".equals(code)
                || "compiler.err.cant.resolve.location".equals(code)
                || "compiler.err.cant.resolve.args".equals(code)
                || "compiler.err.cant.resolve.location.args".equals(code)) {
            Matcher symMatcher = JAVAC_SYMBOL_PATTERN.matcher(diagnosticMessage);
            if (!symMatcher.find()) {
                return false;
            }
            String rawKind = symMatcher.group(1) != null ? symMatcher.group(1) : symMatcher.group(3);
            String kind = normalizeSymbolKind(rawKind);
            String rawSymbol = symMatcher.group(2) != null ? symMatcher.group(2) : symMatcher.group(4);
            String symbol = stripGenericSuffix(rawSymbol);

            if ("package".equals(kind)) {
                return isExternalPackageName(symbol);
            }
            if ("class".equals(kind) || "interface".equals(kind)) {
                if (isExternalPackageName(symbol)
                        || ctx.importedExternalSimpleNames().contains(symbol)
                        || WELL_KNOWN_EXTERNAL_TYPES.contains(symbol)) {
                    return true;
                }
                if (ctx.hasExternalWildcardImport() && !isJdkStandardSimpleType(symbol)) {
                    return true;
                }
                return false;
            }
            if ("variable".equals(kind)) {
                if ("super".equals(symbol) && ctx.isLineInsideExternalSubtype(line)) {
                    return true;
                }
                return ctx.importedExternalStaticNames().contains(symbol)
                        || WELL_KNOWN_EXTERNAL_IDENTIFIERS.contains(symbol)
                        || ctx.importedExternalSimpleNames().contains(symbol)
                        || WELL_KNOWN_EXTERNAL_TYPES.contains(symbol)
                        || ctx.hasExternalStaticWildcardImport();
            }
            if ("method".equals(kind)) {
                if (ctx.importedExternalStaticNames().contains(symbol) || ctx.hasExternalStaticWildcardImport()) {
                    return true;
                }
                if (ctx.isLineInsideExternalSubtype(line)) {
                    Matcher locMatcher = JAVAC_LOCATION_CLASS_PATTERN.matcher(diagnosticMessage);
                    if (locMatcher.find()) {
                        String locFqn = locMatcher.group(1) != null ? locMatcher.group(1) : locMatcher.group(2);
                        String locSimple = simpleNameOf(locFqn);
                        return ctx.classesWithExternalSupertype().contains(locSimple);
                    }
                    return true;
                }
                return false;
            }
        }

        // 其余全部错误（语法错、非法修饰符、类型不兼容 compiler.err.prob.found.req、返回类型错、缺少 return 等）一律严格拦截
        return false;
    }

    private static String normalizeSymbolKind(String rawKind) {
        if (rawKind == null) {
            return "";
        }
        return switch (rawKind) {
            case "类" -> "class";
            case "接口" -> "interface";
            case "变量" -> "variable";
            case "方法" -> "method";
            case "程序包" -> "package";
            case "构造器" -> "constructor";
            default -> rawKind;
        };
    }

    static boolean isExternalPackageName(String packageOrType) {
        if (packageOrType == null || packageOrType.isBlank()) {
            return false;
        }
        String normalized = packageOrType.trim();
        for (String prefix : EXTERNAL_PACKAGE_PREFIXES) {
            String bare = prefix.endsWith(".") ? prefix.substring(0, prefix.length() - 1) : prefix;
            if (normalized.equals(bare) || normalized.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJdkStandardSimpleType(String name) {
        return Set.of(
                "Object", "String", "Integer", "Long", "Double", "Float", "Boolean", "Byte", "Short", "Character",
                "Void", "Number", "Throwable", "Exception", "RuntimeException", "Error", "Thread", "Runnable",
                "List", "Map", "Set", "Collection", "Optional", "Stream", "UUID", "Instant", "Duration", "Path"
        ).contains(name);
    }

    // ==================== 3. TypeScript / TSX / RN / JS 零 RCE 校验器 ====================

    private CodeVerifyResponse verifyTypeScript(
            String sourceCode,
            String language,
            String explicitFilename,
            long startNanos) {
        TscRuntime runtime = resolveTscRuntime();
        if (runtime == null) {
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("tsc_not_available")
                    .language(language)
                    .checker("tsc")
                    .diagnostics(List.of())
                    .warnings(List.of("未检测到可用的 TypeScript 编译器（tsc）或 Node 运行时，已优雅跳过校验"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        }

        boolean acquired = false;
        try {
            acquired = tscSemaphore.tryAcquire(TSC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("tsc_interrupted")
                    .language(language)
                    .checker("tsc")
                    .diagnostics(List.of())
                    .warnings(List.of("代码校验等待队列被中断"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        }

        if (!acquired) {
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("tsc_busy")
                    .language(language)
                    .checker("tsc")
                    .diagnostics(List.of())
                    .warnings(List.of("TypeScript 静态校验队列繁忙，请稍后重试"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        }

        Path tempDir = null;
        Path ambientPath = null;
        Process process = null;
        try {
            tempDir = Files.createTempDirectory("devknowledge-verify-ts-").toRealPath();

            // 3.1 写入最小只读 ambient.d.ts
            ambientPath = tempDir.resolve("ambient.d.ts");
            Files.writeString(ambientPath, MINIMAL_AMBIENT_D_TS, StandardCharsets.UTF_8);
            ambientPath.toFile().setReadOnly();

            // 3.2 写入目标源码文件（严格白名单校验）
            String targetFilename = explicitFilename != null ? explicitFilename : defaultTsFilename(language);
            Path targetPath = resolveStrictChildPath(tempDir, targetFilename, TS_FILENAME_PATTERN);
            Files.writeString(targetPath, sourceCode, StandardCharsets.UTF_8);

            // 3.3 写入单请求隔离 tsconfig.json（强制 noEmit / jsx:react-jsx / skipLibCheck / types:[] / typeRoots:[]）
            boolean allowJs = "javascript".equals(language) || "jsx".equals(language)
                    || targetFilename.endsWith(".js") || targetFilename.endsWith(".jsx");
            Path tsconfigPath = tempDir.resolve("tsconfig.json");
            Files.writeString(tsconfigPath, buildIsolatedTsconfigJson(targetFilename, allowJs), StandardCharsets.UTF_8);

            // 3.4 ProcessBuilder 参数数组执行（绝不使用 Shell 字符串，清空环境变量仅保留最小安全 PATH）
            List<String> command = buildTscCommand(runtime.nodeBin(), runtime.tscPath());
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(tempDir.toFile());
            pb.redirectErrorStream(true);
            pb.environment().clear();
            pb.environment().put("PATH", buildMinimalSafePath(runtime.nodeBin()));

            process = pb.start();
            final InputStream mergedStream = process.getInputStream();
            CompletableFuture<String> outputFuture = CompletableFuture.supplyAsync(
                    () -> readStreamCapped(mergedStream, MAX_TSC_OUTPUT_BYTES));

            boolean finished = process.waitFor(TSC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(1, TimeUnit.SECONDS);
                return CodeVerifyResponse.builder()
                        .verified(false)
                        .skipped(true)
                        .skipReason("tsc_timeout")
                        .language(language)
                        .checker("tsc")
                        .diagnostics(List.of())
                        .warnings(List.of("TypeScript 静态校验超出 5 秒硬超时，已强制终止子进程"))
                        .externalDependencyNotes(List.of())
                        .durationMs(elapsedMillis(startNanos))
                        .build();
            }

            int exitCode = process.exitValue();
            String rawOutput = "";
            try {
                rawOutput = outputFuture.get(1, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 输出读取异常时保留已有空串
            }

            return parseTscOutput(rawOutput, exitCode, language, targetFilename, startNanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("tsc_interrupted")
                    .language(language)
                    .checker("tsc")
                    .diagnostics(List.of())
                    .warnings(List.of("TypeScript 静态校验执行被中断"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        } catch (IOException e) {
            log.warn("TypeScript 沙箱执行失败: {}", e.getMessage());
            return CodeVerifyResponse.builder()
                    .verified(false)
                    .skipped(true)
                    .skipReason("tsc_not_available")
                    .language(language)
                    .checker("tsc")
                    .diagnostics(List.of())
                    .warnings(List.of("无法启动本机 TypeScript 编译器，已跳过静态校验"))
                    .externalDependencyNotes(List.of())
                    .durationMs(elapsedMillis(startNanos))
                    .build();
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            if (ambientPath != null) {
                ambientPath.toFile().setWritable(true);
            }
            deleteRecursivelyQuietly(tempDir);
            tscSemaphore.release();
        }
    }

    /**
     * 构造受控 tsc 命令参数数组（零 Shell 字符串，配合隔离 tsconfig.json 强制 types:[]）
     */
    static List<String> buildTscCommand(Path nodeBin, Path tscPath) {
        return List.of(
                nodeBin.toAbsolutePath().toString(),
                tscPath.toAbsolutePath().toString(),
                "--noEmit",
                "--pretty", "false",
                "--jsx", "react-jsx",
                "--skipLibCheck",
                "-p", "tsconfig.json"
        );
    }

    static String buildIsolatedTsconfigJson(String targetFilename, boolean allowJs) {
        return """
                {
                  "compilerOptions": {
                    "noEmit": true,
                    "pretty": false,
                    "jsx": "react-jsx",
                    "skipLibCheck": true,
                    "types": [],
                    "typeRoots": [],
                    "target": "ES2022",
                    "lib": ["ES2022", "DOM", "DOM.Iterable"],
                    "module": "ESNext",
                    "moduleResolution": "bundler",
                    "allowJs": %s,
                    "strict": false,
                    "noImplicitAny": false,
                    "esModuleInterop": true,
                    "allowSyntheticDefaultImports": true
                  },
                  "files": ["ambient.d.ts", "%s"]
                }
                """.formatted(allowJs ? "true" : "false", targetFilename);
    }

    private CodeVerifyResponse parseTscOutput(
            String rawOutput,
            int exitCode,
            String language,
            String targetFilename,
            long startNanos) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> externalNotes = new ArrayList<>();
        Set<String> seenExternalNotes = new LinkedHashSet<>();

        Diagnostic lastDiag = null;
        if (rawOutput != null && !rawOutput.isBlank()) {
            String[] lines = rawOutput.replace("\r\n", "\n").replace("\r", "\n").split("\n");
            for (String rawLine : lines) {
                if (rawLine.isBlank()) {
                    continue;
                }
                Matcher fileMatch = TSC_FILE_DIAG_PATTERN.matcher(rawLine);
                if (fileMatch.matches()) {
                    String safeFile = extractSafeFileBasename(fileMatch.group(1), targetFilename);
                    int line = parseIntSafe(fileMatch.group(2));
                    int col = parseIntSafe(fileMatch.group(3));
                    String severity = fileMatch.group(4).toLowerCase(Locale.ROOT);
                    String code = fileMatch.group(5);
                    String msg = fileMatch.group(6).trim();

                    // 未声明的第三方/孤立外部模块 TS2307 合理过滤为 externalDependencyNotes，不产生缺 node_modules 假阳性
                    if ("TS2307".equals(code)) {
                        String note = formatExternalNote(safeFile, line, code, msg);
                        if (seenExternalNotes.add(note)) {
                            externalNotes.add(note);
                        }
                        lastDiag = null;
                        continue;
                    }

                    if ("warning".equals(severity)) {
                        warnings.add(safeFile + "(" + line + "," + col + ") [" + code + "] " + msg);
                        lastDiag = null;
                        continue;
                    }

                    Diagnostic diag = Diagnostic.builder()
                            .file(safeFile)
                            .line(line)
                            .column(col)
                            .severity("error".equals(severity) ? "error" : "info")
                            .code(code)
                            .message(msg)
                            .build();
                    diagnostics.add(diag);
                    lastDiag = diag;
                    continue;
                }

                Matcher globalMatch = TSC_GLOBAL_DIAG_PATTERN.matcher(rawLine);
                if (globalMatch.matches()) {
                    String severity = globalMatch.group(1).toLowerCase(Locale.ROOT);
                    String code = globalMatch.group(2);
                    String msg = globalMatch.group(3).trim();
                    if ("TS2307".equals(code)) {
                        String note = "[" + code + "] " + msg;
                        if (seenExternalNotes.add(note)) {
                            externalNotes.add(note);
                        }
                        lastDiag = null;
                        continue;
                    }
                    Diagnostic diag = Diagnostic.builder()
                            .file(targetFilename)
                            .line(0)
                            .column(0)
                            .severity("error".equals(severity) ? "error" : "info")
                            .code(code)
                            .message(msg)
                            .build();
                    diagnostics.add(diag);
                    lastDiag = diag;
                    continue;
                }

                // 续行详情（以 2 个以上空格缩进）附加到上一条诊断消息
                if (lastDiag != null && rawLine.startsWith("  ")) {
                    String appended = lastDiag.getMessage() + " " + rawLine.trim();
                    if (appended.length() <= 600) {
                        lastDiag.setMessage(appended);
                    }
                }
            }
        }

        if (exitCode != 0 && diagnostics.isEmpty() && externalNotes.isEmpty()) {
            diagnostics.add(Diagnostic.builder()
                    .file(targetFilename)
                    .line(0)
                    .column(0)
                    .severity("error")
                    .code("TSC_EXECUTION_ERROR")
                    .message(rawOutput != null && !rawOutput.isBlank()
                            ? compactSingleLine(rawOutput)
                            : "TypeScript 编译器返回非零退出码: " + exitCode)
                    .build());
        }

        boolean hasError = diagnostics.stream().anyMatch(d -> "error".equals(d.getSeverity()));
        return CodeVerifyResponse.builder()
                .verified(!hasError)
                .skipped(false)
                .language(language)
                .checker("tsc")
                .diagnostics(List.copyOf(diagnostics))
                .warnings(List.copyOf(warnings))
                .externalDependencyNotes(List.copyOf(externalNotes))
                .durationMs(elapsedMillis(startNanos))
                .build();
    }

    /**
     * 按契约顺序探测本机 tsc 与 node 可执行文件：
     * 1) app.sandbox.tsc-bin 配置值 -> 2) ../frontend/node_modules/typescript/bin/tsc
     * -> 3) frontend/node_modules/typescript/bin/tsc -> 4) PATH 中的 tsc
     */
    TscRuntime resolveTscRuntime() {
        Path tscPath = resolveTscBinaryPath();
        if (tscPath == null) {
            return null;
        }
        Path nodeBin = resolveNodeBinaryPath();
        if (nodeBin == null) {
            return null;
        }
        return new TscRuntime(nodeBin, tscPath);
    }

    Path resolveTscBinaryPath() {
        List<Path> candidates = new ArrayList<>();
        if (!configuredTscBin.isEmpty()) {
            candidates.add(Path.of(configuredTscBin));
        }
        candidates.addAll(fallbackTscPaths);

        for (Path candidate : candidates) {
            Path resolved = resolveExistingRegularFile(candidate);
            if (resolved != null) {
                return resolved;
            }
        }
        if (searchSystemPath) {
            return findExecutableOnPath("tsc");
        }
        return null;
    }

    private Path resolveNodeBinaryPath() {
        Path fromPath = findExecutableOnPath("node");
        if (fromPath != null) {
            return fromPath;
        }
        for (String commonDir : List.of("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin")) {
            Path candidate = resolveExistingExecutable(Path.of(commonDir, "node"));
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private static Path findExecutableOnPath(String binaryName) {
        String envPath = System.getenv("PATH");
        if (envPath == null || envPath.isBlank()) {
            return null;
        }
        for (String dir : envPath.split(Pattern.quote(File.pathSeparator))) {
            if (dir == null || dir.isBlank()) {
                continue;
            }
            Path candidate = resolveExistingExecutable(Path.of(dir.trim(), binaryName));
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private static Path resolveExistingRegularFile(Path path) {
        if (path == null) {
            return null;
        }
        try {
            if (Files.exists(path)) {
                Path real = path.toRealPath();
                if (Files.isRegularFile(real) && Files.isReadable(real)) {
                    return real;
                }
            }
        } catch (IOException ignored) {
            // 探测下一个路径
        }
        return null;
    }

    private static Path resolveExistingExecutable(Path path) {
        if (path == null) {
            return null;
        }
        try {
            if (Files.exists(path)) {
                Path real = path.toRealPath();
                if (Files.isRegularFile(real) && Files.isExecutable(real)) {
                    return real;
                }
            }
        } catch (IOException ignored) {
            // 探测下一个路径
        }
        return null;
    }

    /**
     * 清空子进程环境后仅构造最小安全 PATH（包含 node 所在目录与 /usr/bin:/bin），零泄露宿主密钥与 NODE_OPTIONS
     */
    static String buildMinimalSafePath(Path nodeBin) {
        Set<String> dirs = new LinkedHashSet<>();
        if (nodeBin != null && nodeBin.getParent() != null) {
            dirs.add(nodeBin.getParent().toAbsolutePath().toString());
        }
        dirs.add("/usr/bin");
        dirs.add("/bin");
        return String.join(File.pathSeparator, dirs);
    }

    private static String defaultTsFilename(String language) {
        return switch (language) {
            case "tsx" -> "VerifyTarget.tsx";
            case "typescript" -> "VerifyTarget.ts";
            case "jsx" -> "VerifyTarget.jsx";
            case "javascript" -> "VerifyTarget.js";
            default -> "VerifyTarget.tsx";
        };
    }

    // ==================== 4. 通用安全与工具方法 ====================

    private static Path resolveStrictChildPath(Path parentDir, String filename, Pattern whitelist) {
        if (filename == null || !whitelist.matcher(filename).matches()) {
            throw new IllegalArgumentException("非法文件名：" + filename);
        }
        Path normalizedParent = parentDir.toAbsolutePath().normalize();
        Path resolved = normalizedParent.resolve(filename).normalize();
        if (!resolved.startsWith(normalizedParent) || !resolved.getParent().equals(normalizedParent)) {
            throw new IllegalArgumentException("检测到路径穿越风险，已拒绝写入文件：" + filename);
        }
        return resolved;
    }

    private static String readStreamCapped(InputStream in, int maxBytes) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int total = 0;
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(chunk)) != -1) {
                if (total < maxBytes) {
                    int writable = Math.min(n, maxBytes - total);
                    buffer.write(chunk, 0, writable);
                    total += writable;
                }
            }
        } catch (IOException ignored) {
            // 进程终止或流关闭时返回已读取部分
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static void closeQuietly(StandardJavaFileManager fileManager) {
        if (fileManager != null) {
            try {
                fileManager.close();
            } catch (IOException ignored) {
                // 忽略关闭异常
            }
        }
    }

    private static void deleteRecursivelyQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    path.toFile().setWritable(true);
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 尽力清理
                }
            });
        } catch (IOException e) {
            log.warn("清理沙箱临时目录失败: {}", e.getMessage());
        }
    }

    private static String extractSafeFileBasename(String rawPath, String fallback) {
        if (rawPath == null || rawPath.isBlank()) {
            return fallback;
        }
        String normalized = rawPath.replace('\\', '/');
        int idx = normalized.lastIndexOf('/');
        String base = idx >= 0 ? normalized.substring(idx + 1) : normalized;
        return base.isBlank() ? fallback : base;
    }

    private static String stripGenericSuffix(String symbol) {
        int lt = symbol.indexOf('<');
        return lt >= 0 ? symbol.substring(0, lt) : symbol;
    }

    private static String simpleNameOf(String fqn) {
        int dot = fqn.lastIndexOf('.');
        return dot >= 0 ? fqn.substring(dot + 1) : fqn;
    }

    private static String formatExternalNote(String file, int line, String code, String message) {
        String loc = line > 0 ? file + ":" + line : file;
        return loc + " [" + code + "] " + compactSingleLine(message);
    }

    private static String compactSingleLine(String text) {
        if (text == null) {
            return "";
        }
        String compacted = text.replaceAll("\\s+", " ").trim();
        return compacted.length() > 400 ? compacted.substring(0, 400) + "..." : compacted;
    }

    private static int parseIntSafe(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int[] offsetToLineColumn(String text, int offset) {
        int line = 1;
        int col = 1;
        int limit = Math.min(Math.max(0, offset), text.length());
        for (int i = 0; i < limit; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                col = 1;
            } else {
                col++;
            }
        }
        return new int[]{line, col};
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    // ==================== 内部记录类型 ====================

    record PreparedInput(String sourceCode, String language, String filename) {}

    record ExtractedCode(String code, String inferredLanguage) {}

    private record FencedBlock(String language, String content) {}

    record TscRuntime(Path nodeBin, Path tscPath) {}

    private record JavaAstContext(
            Set<String> importedExternalSimpleNames,
            Set<String> importedExternalStaticNames,
            boolean hasExternalWildcardImport,
            boolean hasExternalStaticWildcardImport,
            Set<String> classesWithExternalSupertype,
            Map<String, int[]> classLineRanges) {

        boolean isLineInsideExternalSubtype(int line) {
            if (classesWithExternalSupertype.isEmpty()) {
                return false;
            }
            if (line <= 0) {
                return true;
            }
            for (String cls : classesWithExternalSupertype) {
                int[] range = classLineRanges.get(cls);
                if (range != null && line >= range[0] && line <= range[1]) {
                    return true;
                }
            }
            return false;
        }
    }
}
