package com.xiaozhi.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.xiaozhi.support.ProductionClasses;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackages;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模块边界、分层依赖禁止项与缓存序列化底线。
 * 全模块类图复用 {@link ProductionClasses}；dialogue 类依赖 xiaozhi-server 对其的 test 作用域依赖。
 */
class ModuleBoundaryArchTest {

    private static final String PORT_PACKAGE = "com.xiaozhi.common.port";

    private static final String[] DOWNSTREAM_PACKAGES = {
        "com.xiaozhi.dialogue..", "com.xiaozhi.communication..", "com.xiaozhi.ai.."
    };
    private static final String[] PACKAGES_ALLOWED_DOMAIN = {
        "com.xiaozhi.config..", "com.xiaozhi.device..", "com.xiaozhi.role.."
    };
    private static final String[] NOT_BUSINESS_PACKAGES = {
        "com.xiaozhi.common.domain..", "com.xiaozhi.communication.domain.."
    };

    /** 仅允许 xiaozhi-ai 使用的 AI SDK */
    private static final String[] AI_SDK_PACKAGES = {
        "org.springframework.ai..", "io.modelcontextprotocol..", "com.alibaba.dashscope..", "com.alibaba.nls..",
        "com.tencent..", "cn.xfyun..", "com.coze..", "com.k2fsa..", "org.vosk..",
        "io.github.imfangs..", "io.github.whitemagic2014.."
    };

    /** 非 AI 云服务 SDK，归 xiaozhi-service 对应业务包 */
    private static final String[] NON_AI_SDK_PACKAGES = {
        "com.aliyun..", "com.aliyuncs..", "com.qcloud..", "software.amazon..", "io.github.biezhi.."
    };

    private static final String[] THIRD_PARTY_SDK_PACKAGES =
        Stream.concat(Stream.of(AI_SDK_PACKAGES), Stream.of(NON_AI_SDK_PACKAGES)).toArray(String[]::new);

    /** common 引用 AI SDK 存量豁免：Speech 暂继承 Spring AI Speech 基类 */
    private static final Set<String> COMMON_AI_SDK_KNOWN_VIOLATIONS = Set.of(
        "com.xiaozhi.common.Speech"
    );

    /** 跨业务包共享关联表 Mapper 存量豁免：角色权限关联表由 authrole/permission 共用 */
    private static final Set<String> SHARED_JOIN_MAPPERS = Set.of(
        "com.xiaozhi.authrolepermission.dal.mysql.mapper.AuthRolePermissionMapper"
    );

    /** server 直连 Redis 存量豁免：仅 server 进程内使用的限流计数 */
    private static final Set<String> SERVER_REDIS_KNOWN_VIOLATIONS = Set.of(
        "com.xiaozhi.server.config.RateLimitInterceptor"
    );

    /** domain 依赖 Spring 存量豁免：领域事件基类直接继承 ApplicationEvent */
    private static final Set<String> DOMAIN_SPRING_KNOWN_VIOLATIONS = Set.of(
        "com.xiaozhi.common.domain.AbstractDomainEvent"
    );

    /** 聚合根产出 BO 存量豁免：mergePatch 为带领域语义的合并判定而非字段快照 */
    private static final Set<String> DOMAIN_TRANSPORT_KNOWN_VIOLATIONS = Set.of(
        "com.xiaozhi.config.domain.AiConfig.mergePatch(com.xiaozhi.common.model.bo.ConfigBO)"
    );

    /** 返回 JDK final 不可变集合的工厂方法，写 Redis 缓存缺 @class 导致反序列化失败 */
    private static final Set<String> IMMUTABLE_FACTORIES = Set.of(
        "java.util.List.of", "java.util.Set.of", "java.util.Map.of", "java.util.Map.ofEntries",
        "java.util.List.copyOf", "java.util.Set.copyOf", "java.util.Map.copyOf",
        "java.util.stream.Stream.toList",
        "java.util.stream.Collectors.toUnmodifiableList",
        "java.util.stream.Collectors.toUnmodifiableSet",
        "java.util.stream.Collectors.toUnmodifiableMap",
        "java.util.Collections.emptyList", "java.util.Collections.emptySet", "java.util.Collections.emptyMap",
        "java.util.Collections.singletonList", "java.util.Collections.singleton", "java.util.Collections.singletonMap"
    );

    private static JavaClasses xiaozhiClasses;
    private static JavaClasses serverClasses;
    private static JavaClasses serviceAndAiClasses;
    private static JavaClasses commonAndServiceClasses;

    @BeforeAll
    static void importClasses() {
        xiaozhiClasses = ProductionClasses.all();
        serverClasses = ProductionClasses.inModules("server");
        serviceAndAiClasses = ProductionClasses.inModules("service", "ai");
        commonAndServiceClasses = ProductionClasses.inModules("common", "service");
    }

    @Test
    void everyModuleIsImportedAndRecognized() {
        Map<String, Long> counts = xiaozhiClasses.stream()
            .collect(Collectors.groupingBy(javaClass -> String.valueOf(ProductionClasses.moduleOf(javaClass)), Collectors.counting()));
        assertThat(counts.keySet()).as("五个模块编译产物须全部在场").containsExactlyInAnyOrderElementsOf(ProductionClasses.MODULES);
        counts.forEach((module, count) -> assertThat(count).as("xiaozhi-" + module).isGreaterThanOrEqualTo(30));
    }

    @Test
    void webTypesStopAtServer() {
        noClasses()
            .should().dependOnClassesThat()
            .resideInAnyPackage("jakarta.servlet..", "org.springframework.web.multipart..", "cn.dev33.satoken.stp..")
            .orShould().dependOnClassesThat().haveFullyQualifiedName(SseEmitter.class.getName())
            .because("Web、上传、SSE 与 Sa-Token 类型应止于 server 模块")
            .check(serviceAndAiClasses);
    }

    @Test
    void commonAndServiceDoNotDependOnAiSdk() {
        DescribedPredicate<JavaClass> aiSdk = resideInAnyPackage(AI_SDK_PACKAGES);
        Set<String> users = new TreeSet<>();
        for (JavaClass javaClass : commonAndServiceClasses) {
            boolean usesAiSdk = javaClass.getDirectDependenciesFromSelf().stream()
                .anyMatch(dep -> aiSdk.test(dep.getTargetClass()));
            if (usesAiSdk) {
                String name = javaClass.getName();
                users.add(name.contains("$") ? name.substring(0, name.indexOf('$')) : name);
            }
        }
        assertThat(users).as("AI SDK 调用仅允许位于 xiaozhi-ai").isEqualTo(COMMON_AI_SDK_KNOWN_VIOLATIONS);
    }

    @Test
    void downstreamModulesDoNotReachIntoPersistenceOrServiceImpl() {
        noClasses()
            .that().resideInAnyPackage(DOWNSTREAM_PACKAGES)
            .should().dependOnClassesThat().resideInAnyPackage("..domain.repository..", "..dal..")
            .because("Repository、Mapper 与 DO 仅归 service 模块内部使用")
            .check(xiaozhiClasses);

        noClasses()
            .that().resideInAnyPackage(DOWNSTREAM_PACKAGES)
            .should().dependOnClassesThat(
                resideInAPackage("..service.impl..").and(resideOutsideOfPackages(DOWNSTREAM_PACKAGES)))
            .because("下游模块只能依赖 Service 接口或 common/port")
            .check(xiaozhiClasses);
    }

    @Test
    void serverModuleDoesNotDependOnProviderSdkOrDal() {
        JavaClass baseDO = xiaozhiClasses.get("com.xiaozhi.common.dal.mysql.dataobject.BaseDO");
        assertThat(resideInAPackage("..dal..").test(baseDO))
            .as("BaseDO 必须落在 ..dal.. 判定面内")
            .isTrue();

        noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(THIRD_PARTY_SDK_PACKAGES)
            .because("第三方服务 SDK 不得进入 server 模块")
            .check(serverClasses);

        noClasses()
            .should().dependOnClassesThat().resideInAPackage("..dal..")
            .because("server 模块不得直接引用 Mapper 或 DO")
            .check(serverClasses);
    }

    @Test
    void onlyWhitelistedPackagesHaveDomainLayer() {
        JavaClass abstractEvent = xiaozhiClasses.get("com.xiaozhi.common.domain.AbstractDomainEvent");
        assertThat(resideInAnyPackage("com.xiaozhi..domain..", "com.xiaozhi..infrastructure..").test(abstractEvent))
            .as("common.domain 必须落在判定面内")
            .isTrue();

        classes()
            .that().resideInAnyPackage("com.xiaozhi..domain..", "com.xiaozhi..infrastructure..")
            .and().resideOutsideOfPackages(NOT_BUSINESS_PACKAGES)
            .should().resideInAnyPackage(PACKAGES_ALLOWED_DOMAIN)
            .because("domain/ 与 infrastructure/ 仅限具备跨字段不变量与多写入口的领域包")
            .check(xiaozhiClasses);
    }

    @Test
    void convertersStayPureAndStateless() {
        noClasses()
            .that().resideInAPackage("..convert..")
            .should().dependOnClassesThat()
            .haveFullyQualifiedName("jakarta.annotation.Resource")
            .orShould().dependOnClassesThat()
            .haveFullyQualifiedName("org.springframework.beans.factory.annotation.Autowired")
            .orShould().dependOnClassesThat()
            .resideInAnyPackage("..mapper..", "..repository..", "..service..")
            .because("转换器只做无状态字段映射，禁止注入或访问持久化与服务层")
            .check(xiaozhiClasses);
    }

    @Test
    void domainLayerStaysFrameworkPersistenceAndTransportFree() {
        noClasses()
            .that().resideInAPackage("..domain..")
            .and(not(hasNameIn(DOMAIN_SPRING_KNOWN_VIOLATIONS)))
            .should().dependOnClassesThat().resideInAPackage("org.springframework..")
            .orShould().dependOnClassesThat().resideInAPackage("..dal..")
            .because("领域层保持纯净，不依赖 Spring 或 DAL")
            .check(xiaozhiClasses);

        noMethods()
            .that().areDeclaredInClassesThat().resideInAPackage("..domain..")
            .and(not(hasFullNameIn(DOMAIN_TRANSPORT_KNOWN_VIOLATIONS)))
            .should().haveRawReturnType(resideInAnyPackage("..common.model.bo..", "..common.model.resp.."))
            .because("聚合根不得反向产出传输对象，映射归 Converter/Convert")
            .check(xiaozhiClasses);
    }

    @Test
    void controllersAndCrossPackagePersistenceBoundariesHold() {
        noClasses()
            .that().haveSimpleNameEndingWith("Controller")
            .should().dependOnClassesThat().resideInAPackage("..domain.repository..")
            .because("Controller 不得绕过 AppService 直连 Repository")
            .check(xiaozhiClasses);

        classes()
            .should(notDependOnForeignPersistence())
            .because("Repository 与 Mapper 仅限本顶层业务包使用")
            .check(xiaozhiClasses);
    }

    @Test
    void portsDoNotExposeProviderSdkTypes() {
        assertThat(xiaozhiClasses.that(resideInAPackage(PORT_PACKAGE)))
            .as("common/port 类数下限哨兵")
            .hasSizeGreaterThanOrEqualTo(4);

        classes()
            .that().resideInAPackage(PORT_PACKAGE)
            .should(notExposeProviderSdkTypes())
            .because("common/port 接口签名及超类链不得携带第三方 SDK 类型")
            .check(xiaozhiClasses);
    }

    @Test
    void serverModuleDoesNotTalkToRedisDirectly() {
        noClasses()
            .that(not(hasNameIn(SERVER_REDIS_KNOWN_VIOLATIONS)))
            .should().dependOnClassesThat()
            .resideInAnyPackage("org.springframework.data.redis..", "org.redisson..")
            .because("server 应通过 common 抽象访问 Redis")
            .check(serverClasses);
    }

    @Test
    void cacheableMethodsDoNotBuildImmutableCollections() {
        ArchRule rule = methods()
            .that().areAnnotatedWith(Cacheable.class)
            .or().areAnnotatedWith(CachePut.class)
            .should(notBuildImmutableCollection())
            .because("JDK 不可变集合为 final 实现，Redis 缓存反序列化缺少 @class 会抛异常");

        rule.check(xiaozhiClasses);
    }

    private static ArchCondition<JavaClass> notDependOnForeignPersistence() {
        return new ArchCondition<>("不跨业务包依赖 Repository 或 Mapper") {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                String ownPackage = businessPackageOf(item.getName());
                for (Dependency dependency : item.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass();
                    String pkg = target.getPackageName();
                    if (!pkg.endsWith(".domain.repository") && !pkg.endsWith(".dal.mysql.mapper")) {
                        continue;
                    }
                    if (SHARED_JOIN_MAPPERS.contains(target.getName())) {
                        continue;
                    }
                    String targetPackage = businessPackageOf(target.getName());
                    if (!ownPackage.equals(targetPackage)) {
                        events.add(SimpleConditionEvent.violated(item,
                            item.getName() + " 跨包依赖 " + target.getName()));
                    }
                }
            }
        };
    }

    private static ArchCondition<JavaClass> notExposeProviderSdkTypes() {
        DescribedPredicate<JavaClass> sdkType = resideInAnyPackage(THIRD_PARTY_SDK_PACKAGES);
        return new ArchCondition<>("签名及超类链不含第三方 SDK 类型") {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                Set<String> findings = new LinkedHashSet<>();
                for (Dependency dependency : item.getDirectDependenciesFromSelf()) {
                    JavaClass target = dependency.getTargetClass();
                    if (sdkType.test(target)) {
                        findings.add(item.getName() + " 依赖 SDK " + target.getName());
                        continue;
                    }
                    Stream.concat(target.getAllRawSuperclasses().stream(), target.getAllRawInterfaces().stream())
                        .filter(sdkType::test)
                        .forEach(s -> findings.add(item.getName() + " 经 " + target.getName() + " 依赖 SDK " + s.getName()));
                }
                findings.forEach(finding -> events.add(SimpleConditionEvent.violated(item, finding)));
            }
        };
    }

    private static ArchCondition<JavaMethod> notBuildImmutableCollection() {
        return new ArchCondition<>("不构造 JDK 不可变集合") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                for (JavaCodeUnit reached : reachableWithinClass(method)) {
                    for (JavaCall<?> call : reached.getCallsFromSelf()) {
                        String target = call.getTarget().getOwner().getName() + "." + call.getTarget().getName();
                        if (IMMUTABLE_FACTORIES.contains(target)) {
                            events.add(SimpleConditionEvent.violated(method,
                                method.getFullName() + " 经 " + reached.getName() + " 调用了 " + target));
                        }
                    }
                }
            }
        };
    }

    private static Set<JavaCodeUnit> reachableWithinClass(JavaMethod start) {
        Set<JavaCodeUnit> reached = new HashSet<>();
        Deque<JavaCodeUnit> pending = new ArrayDeque<>(List.of(start));
        while (!pending.isEmpty()) {
            JavaCodeUnit unit = pending.pop();
            if (!reached.add(unit)) {
                continue;
            }
            unit.getCallsFromSelf().stream()
                .filter(call -> call.getTargetOwner().equals(start.getOwner()))
                .flatMap(call -> call.getTarget().resolveMember().stream())
                .forEach(pending::push);
        }
        return reached;
    }

    private static String businessPackageOf(String className) {
        String prefix = "com.xiaozhi.";
        if (!className.startsWith(prefix)) {
            return "";
        }
        String rest = className.substring(prefix.length());
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    private static DescribedPredicate<JavaMethod> hasFullNameIn(Set<String> fullNames) {
        return DescribedPredicate.describe("白名单方法", method -> fullNames.contains(method.getFullName()));
    }

    private static DescribedPredicate<JavaClass> hasNameIn(Set<String> names) {
        return DescribedPredicate.describe("白名单类", javaClass -> names.contains(javaClass.getName()));
    }
}
