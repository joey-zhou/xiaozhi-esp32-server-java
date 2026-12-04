package com.xiaozhi.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.xiaozhi.common.annotation.AuditLog;
import com.xiaozhi.common.annotation.CheckOwner;
import com.xiaozhi.common.annotation.CheckOwners;
import com.xiaozhi.common.annotation.Sensitive;
import com.xiaozhi.security.ownership.OwnershipChecker;
import com.xiaozhi.security.ownership.OwnershipConfig;
import com.xiaozhi.support.ProductionClasses;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 安全、资源归属与审计脱敏核心底线：
 * <ul>
 *   <li>{@code @CheckOwner} 的 SpEL 参数名真实存在、resource 均已注册 checker、带资源 id 的端点不漏归属校验；</li>
 *   <li>写接口覆盖 {@code @AuditLog}（豁免显式登记）且 {@code @AuditLog} 只打在 Controller；</li>
 *   <li>Controller 请求入参 DTO/record/父类命中敏感词须标 {@code @Sensitive}。</li>
 * </ul>
 */
class SecurityAuditArchTest {

    private static final String BASE_PACKAGE = "com.xiaozhi.";
    private static final String REQ_PACKAGE = "com.xiaozhi.common.model.req";

    private static final Pattern VARIABLE_REFERENCE = Pattern.compile("#(\\w+)");
    private static final Set<String> BUILTIN_VARIABLES = Set.of("root", "this");
    private static final ParameterNameDiscoverer PARAMETER_NAME_DISCOVERER = new DefaultParameterNameDiscoverer();
    private static final Pattern RESOURCE_ID = Pattern.compile(".*Ids?");

    /** 归属由 Service 自判或仅按管理员权限键的端点 */
    private static final Set<String> OWNERSHIP_SELF_CHECKED = Set.of(
        "AuthRoleController#assignPermissions",
        "AuthRoleController#getPermissionConfig",
        "ConversationController#rename",
        "WebChatController#close"
    );

    /** 不落库或已有独立消息记录、刻意不写审计日志的写接口 */
    private static final Set<String> NOT_AUDITED_BY_DESIGN = Set.of(
        "ConfigController#test",
        "WebChatController#open",
        "WebChatController#close",
        "WebChatController#stream"
    );

    private static final Set<String> EXACT_SENSITIVE_NAMES = Set.of("ak", "sk", "appsecret");
    private static final List<String> SENSITIVE_PARTS = List.of(
        "secret", "password", "passwd", "pwd", "apikey", "apisecret",
        "accesskey", "secretkey", "privatekey", "credential", "token", "passphrase"
    );

    private static JavaClasses xiaozhiClasses;

    @BeforeAll
    static void importClasses() {
        xiaozhiClasses = ProductionClasses.all();
    }

    @Test
    void checkOwnerExpressionsAndResourcesAreValid() {
        List<Method> annotated = checkOwnerMethods();
        assertThat(annotated).as("扫不到 @CheckOwner 说明扫描范围异常").isNotEmpty();

        Set<String> registered = registeredResources();
        List<String> violations = new ArrayList<>();
        Set<String> usedResources = new TreeSet<>();

        for (Method method : annotated) {
            String[] paramNames = PARAMETER_NAME_DISCOVERER.getParameterNames(method);
            if (paramNames == null) {
                violations.add(method + " 缺少 -parameters 编译参数名");
                continue;
            }
            Set<String> known = new HashSet<>(Arrays.asList(paramNames));
            known.addAll(BUILTIN_VARIABLES);
            for (int i = 0; i < paramNames.length; i++) {
                known.add("a" + i);
                known.add("p" + i);
            }
            for (CheckOwner annotation : method.getAnnotationsByType(CheckOwner.class)) {
                usedResources.add(annotation.resource());
                Matcher matcher = VARIABLE_REFERENCE.matcher(annotation.id());
                while (matcher.find()) {
                    if (!known.contains(matcher.group(1))) {
                        violations.add(method + " 引用不存在的参数 #" + matcher.group(1));
                    }
                }
            }
        }

        assertThat(violations).isEmpty();
        assertThat(usedResources).isNotEmpty().isSubsetOf(registered);
    }

    @Test
    void endpointsTakingResourceIdCheckOwnership() {
        Set<String> unchecked = new TreeSet<>();
        for (Method method : endpointMethods()) {
            if (method.isAnnotationPresent(CheckOwner.class) || method.isAnnotationPresent(CheckOwners.class)
                || ArchitectureFixtures.isDeviceProtocolEndpoint(method)) {
                continue;
            }
            if (takesResourceId(method)) {
                unchecked.add(method.getDeclaringClass().getSimpleName() + "#" + method.getName());
            }
        }
        assertThat(unchecked)
            .as("带资源 id 的端点须标 @CheckOwner 或登记在 OWNERSHIP_SELF_CHECKED")
            .isEqualTo(new TreeSet<>(OWNERSHIP_SELF_CHECKED));
    }

    @Test
    void writeEndpointsAreAuditedAndAuditLogStaysOnControllers() {
        List<Method> writes = writeEndpoints().toList();
        assertThat(writes.size()).as("写接口扫描下限哨兵").isGreaterThan(30);

        Set<String> unaudited = writes.stream()
            .filter(m -> !m.isAnnotationPresent(AuditLog.class))
            .filter(m -> !ArchitectureFixtures.isDeviceProtocolEndpoint(m))
            .map(m -> m.getDeclaringClass().getSimpleName() + "#" + m.getName())
            .collect(Collectors.toCollection(TreeSet::new));

        assertThat(unaudited).isEqualTo(new TreeSet<>(NOT_AUDITED_BY_DESIGN));

        methods()
            .that().areAnnotatedWith(AuditLog.class)
            .should().beDeclaredInClassesThat().haveSimpleNameEndingWith("Controller")
            .because("@AuditLog 只应打在 Controller 上，避免审计切面直接序列化 BO/DO")
            .check(xiaozhiClasses);
    }

    @Test
    void sensitiveFieldsInRequestDtosAreAnnotated() {
        Set<Class<?>> rootTypes = new HashSet<>();
        int auditMethodCount = 0;

        for (JavaClass javaClass : xiaozhiClasses) {
            Class<?> clazz = javaClass.reflect();
            boolean isController = isControllerClass(clazz);
            if (clazz.getSimpleName().endsWith("Req") || REQ_PACKAGE.equals(clazz.getPackageName())) {
                rootTypes.add(clazz);
            }
            for (Method method : clazz.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge()) {
                    continue;
                }
                boolean isEndpoint = isController && Modifier.isPublic(method.getModifiers())
                    && AnnotatedElementUtils.hasAnnotation(method, RequestMapping.class);
                boolean isAudit = AnnotatedElementUtils.hasAnnotation(method, AuditLog.class);
                if (isAudit) {
                    auditMethodCount++;
                }
                if (!isEndpoint && !isAudit) {
                    continue;
                }
                for (Type paramType : method.getGenericParameterTypes()) {
                    collectDomainTypes(paramType, rootTypes);
                }
            }
        }

        Set<Class<?>> inspected = expandDtoGraph(rootTypes);
        Set<String> unannotatedFields = new TreeSet<>();
        int sensitiveCount = 0;
        for (Class<?> type : inspected) {
            sensitiveCount += checkDeclaredFields(type, unannotatedFields);
        }

        assertThat(auditMethodCount).as("@AuditLog 方法扫描哨兵").isGreaterThanOrEqualTo(20);
        assertThat(sensitiveCount).as("敏感字段扫描哨兵").isGreaterThanOrEqualTo(10);
        assertThat(unannotatedFields).as("命中敏感语义的请求 DTO 字段须标 @Sensitive").isEmpty();
    }

    private static List<Method> checkOwnerMethods() {
        List<Method> methods = new ArrayList<>();
        for (JavaClass javaClass : xiaozhiClasses) {
            for (JavaMethod method : javaClass.getMethods()) {
                if (method.isAnnotatedWith(CheckOwner.class) || method.isAnnotatedWith(CheckOwners.class)) {
                    methods.add(method.reflect());
                }
            }
        }
        return methods;
    }

    private static List<Method> endpointMethods() {
        List<Method> methods = new ArrayList<>();
        for (JavaClass controller : xiaozhiClasses) {
            if (!controller.isAnnotatedWith(RestController.class) && !controller.isAnnotatedWith(Controller.class)) {
                continue;
            }
            for (JavaMethod method : controller.getMethods()) {
                if (method.isAnnotatedWith(RequestMapping.class) || method.getAnnotations().stream()
                    .anyMatch(ann -> ann.getRawType().isAnnotatedWith(RequestMapping.class))) {
                    methods.add(method.reflect());
                }
            }
        }
        return methods;
    }

    private static Stream<Method> writeEndpoints() {
        return xiaozhiClasses.stream()
            .filter(javaClass -> javaClass.isAnnotatedWith(RestController.class))
            .flatMap(javaClass -> Arrays.stream(javaClass.reflect().getDeclaredMethods()))
            .filter(m -> m.isAnnotationPresent(PostMapping.class) || m.isAnnotationPresent(PutMapping.class)
                || m.isAnnotationPresent(PatchMapping.class) || m.isAnnotationPresent(DeleteMapping.class));
    }

    private static boolean takesResourceId(Method method) {
        String[] names = PARAMETER_NAME_DISCOVERER.getParameterNames(method);
        Parameter[] params = method.getParameters();
        for (int i = 0; i < params.length; i++) {
            if (!params[i].isAnnotationPresent(PathVariable.class) && !params[i].isAnnotationPresent(RequestParam.class)) {
                continue;
            }
            String name = names == null ? params[i].getName() : names[i];
            if (RESOURCE_ID.matcher(name).matches()) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> registeredResources() {
        Set<String> resources = new LinkedHashSet<>();
        OwnershipConfig config = new OwnershipConfig();
        for (Method method : config.getClass().getDeclaredMethods()) {
            if (!OwnershipChecker.class.isAssignableFrom(method.getReturnType())
                || !Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            Object[] args = Arrays.stream(method.getParameterTypes()).map(t -> (Object) mock(t)).toArray();
            try {
                resources.add(((OwnershipChecker) method.invoke(config, args)).getResource());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("无法实例化归属检查器: " + method, e);
            }
        }
        return resources;
    }

    private static boolean isControllerClass(Class<?> clazz) {
        return !clazz.isInterface()
            && (AnnotatedElementUtils.hasAnnotation(clazz, RestController.class)
                || AnnotatedElementUtils.hasAnnotation(clazz, Controller.class)
                || clazz.getSimpleName().endsWith("Controller"));
    }

    private static Set<Class<?>> expandDtoGraph(Set<Class<?>> roots) {
        Set<Class<?>> visited = new HashSet<>();
        Deque<Class<?>> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            Class<?> current = queue.poll();
            if (!isDomainDto(current) || !visited.add(current)) {
                continue;
            }
            Class<?> superClass = current.getSuperclass();
            if (superClass != null && superClass != Object.class && isDomainDto(superClass)) {
                queue.add(superClass);
            }
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Set<Class<?>> nested = new HashSet<>();
                collectDomainTypes(field.getGenericType(), nested);
                nested.stream().filter(t -> !visited.contains(t)).forEach(queue::add);
            }
        }
        return visited;
    }

    private static int checkDeclaredFields(Class<?> type, Set<String> unannotatedFields) {
        int sensitiveCount = 0;
        Map<String, RecordComponent> components = new HashMap<>();
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                components.put(component.getName(), component);
            }
        }
        for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            if (!isValueHoldingType(field.getGenericType(), field.getType())
                || !matchesSensitiveSemantics(field.getName())) {
                continue;
            }
            sensitiveCount++;
            RecordComponent component = components.get(field.getName());
            boolean annotated = field.isAnnotationPresent(Sensitive.class)
                || (component != null && component.isAnnotationPresent(Sensitive.class));
            if (!annotated) {
                unannotatedFields.add(type.getName() + "#" + field.getName());
            }
        }
        return sensitiveCount;
    }

    private static void collectDomainTypes(Type type, Set<Class<?>> collector) {
        if (type instanceof Class<?> clazz) {
            if (clazz.isArray()) {
                collectDomainTypes(clazz.getComponentType(), collector);
            } else if (isDomainDto(clazz)) {
                collector.add(clazz);
            }
        } else if (type instanceof ParameterizedType parameterized) {
            collectDomainTypes(parameterized.getRawType(), collector);
            for (Type arg : parameterized.getActualTypeArguments()) {
                collectDomainTypes(arg, collector);
            }
        } else if (type instanceof GenericArrayType arrayType) {
            collectDomainTypes(arrayType.getGenericComponentType(), collector);
        } else if (type instanceof WildcardType wildcard) {
            for (Type bound : wildcard.getUpperBounds()) {
                collectDomainTypes(bound, collector);
            }
            for (Type bound : wildcard.getLowerBounds()) {
                collectDomainTypes(bound, collector);
            }
        } else if (type instanceof TypeVariable<?> tv) {
            for (Type bound : tv.getBounds()) {
                collectDomainTypes(bound, collector);
            }
        }
    }

    private static boolean isDomainDto(Class<?> clazz) {
        return clazz != null && !clazz.isPrimitive() && !clazz.isEnum() && !clazz.isAnnotation()
            && !clazz.isInterface() && clazz.getName().startsWith(BASE_PACKAGE)
            && !isIgnoredServletOrMultipartType(clazz);
    }

    private static boolean isIgnoredServletOrMultipartType(Class<?> clazz) {
        return ServletRequest.class.isAssignableFrom(clazz)
            || ServletResponse.class.isAssignableFrom(clazz)
            || HttpSession.class.isAssignableFrom(clazz)
            || MultipartFile.class.isAssignableFrom(clazz)
            || (clazz.isArray() && MultipartFile.class.isAssignableFrom(clazz.getComponentType()));
    }

    private static boolean isValueHoldingType(Type genericType, Class<?> rawType) {
        if (CharSequence.class.isAssignableFrom(rawType) || rawType == Object.class
            || rawType == char[].class || rawType == byte[].class || Map.class.isAssignableFrom(rawType)) {
            return true;
        }
        if (rawType.isArray()) {
            return isValueHoldingType(rawType.getComponentType(), rawType.getComponentType());
        }
        if (Collection.class.isAssignableFrom(rawType) || Iterable.class.isAssignableFrom(rawType)
            || Optional.class.isAssignableFrom(rawType)) {
            if (genericType instanceof ParameterizedType parameterized) {
                return Arrays.stream(parameterized.getActualTypeArguments()).anyMatch(arg -> {
                    Class<?> argRaw = rawClassOf(arg);
                    return argRaw != null && isValueHoldingType(arg, argRaw);
                });
            }
            return true;
        }
        return false;
    }

    private static Class<?> rawClassOf(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof ParameterizedType p && p.getRawType() instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof WildcardType w && w.getUpperBounds().length > 0) {
            return rawClassOf(w.getUpperBounds()[0]);
        }
        return null;
    }

    private static boolean matchesSensitiveSemantics(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String normalized = name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        return EXACT_SENSITIVE_NAMES.contains(normalized)
            || SENSITIVE_PARTS.stream().anyMatch(normalized::contains);
    }
}
