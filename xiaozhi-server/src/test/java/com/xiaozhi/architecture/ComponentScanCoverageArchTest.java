package com.xiaozhi.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.xiaozhi.DialogueApplication;
import com.xiaozhi.XiaozhiApplication;
import com.xiaozhi.support.ProductionClasses;
import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 核对 server 与 dialogue 双启动入口的 {@code @ComponentScan} 与 {@code @MapperScan}，
 * 避免新增业务包漏登记导致进程启动时注入失败或接口静默缺失。
 */
class ComponentScanCoverageArchTest {

    /** dialogue 进程刻意不扫描的纯管理后台包 */
    private static final Map<Class<?>, Set<String>> NOT_SCANNED_BY_DESIGN = Map.of(
        XiaozhiApplication.class, Set.of(),
        DialogueApplication.class, Set.of(
            "com.xiaozhi.agent",
            "com.xiaozhi.authrole",
            "com.xiaozhi.authrolepermission",
            "com.xiaozhi.music",
            "com.xiaozhi.operationlog",
            "com.xiaozhi.permission",
            "com.xiaozhi.security",
            "com.xiaozhi.service",
            "com.xiaozhi.template",
            "com.xiaozhi.userauth"
        )
    );

    private static JavaClasses serverRuntimeClasses;
    private static JavaClasses dialogueRuntimeClasses;

    @BeforeAll
    static void importClasses() {
        serverRuntimeClasses = ProductionClasses.inModules("common", "service", "ai", "server");
        dialogueRuntimeClasses = ProductionClasses.inModules("common", "service", "ai", "dialogue");
    }

    @Test
    void scanListsAreActuallyRead() {
        for (Class<?> entryPoint : List.of(XiaozhiApplication.class, DialogueApplication.class)) {
            assertThat(componentScanPackages(entryPoint)).hasSizeGreaterThan(5);
            assertThat(mapperScanPackages(entryPoint)).hasSizeGreaterThan(5);
        }
    }

    @Test
    void serverEntryPointCoversAllBeansAndInjections() {
        assertThat(missingPackages(XiaozhiApplication.class, serverRuntimeClasses))
            .as("XiaozhiApplication 漏扫的注入目标包")
            .isEmpty();
        assertThat(unscannedBeanPackages(XiaozhiApplication.class, serverRuntimeClasses))
            .as("XiaozhiApplication 漏扫的 Bean 所在包")
            .isEmpty();
    }

    @Test
    void dialogueEntryPointCoversAllBeansAndInjections() {
        assertThat(missingPackages(DialogueApplication.class, dialogueRuntimeClasses))
            .as("DialogueApplication 漏扫的注入目标包")
            .isEmpty();
        assertThat(unscannedBeanPackages(DialogueApplication.class, dialogueRuntimeClasses))
            .as("DialogueApplication 漏扫的 Bean 所在包")
            .isEmpty();
    }

    @Test
    void multiConstructorSpringBeansDeclareAutowiredOrNoArg() {
        List<String> ambiguous = new ArrayList<>();
        for (JavaClass bean : ProductionClasses.all()) {
            if (!bean.isMetaAnnotatedWith(Component.class) || bean.isInterface()
                || bean.getModifiers().contains(JavaModifier.ABSTRACT) || bean.isAnnotation()) {
                continue;
            }
            Set<JavaConstructor> ctors = bean.getConstructors();
            if (ctors.size() <= 1) {
                continue;
            }
            boolean hasAutowired = ctors.stream().anyMatch(c -> c.isAnnotatedWith(Autowired.class));
            boolean hasNoArg = ctors.stream().anyMatch(c -> c.getRawParameterTypes().isEmpty());
            if (!hasAutowired && !hasNoArg) {
                ambiguous.add(bean.getName());
            }
        }
        assertThat(ambiguous)
            .as("含多个构造器的 Spring Bean 必须声明 @Autowired 入口或无参构造器，否则启动时报 BeanInstantiationException")
            .isEmpty();
    }

    private static Set<String> missingPackages(Class<?> entryPoint, JavaClasses runtimeClasses) {
        Set<String> scanned = componentScanPackages(entryPoint);
        Set<String> mapperScanned = mapperScanPackages(entryPoint);
        Set<String> missing = new TreeSet<>();

        for (JavaClass bean : springBeans(runtimeClasses)) {
            if (!covered(bean.getPackageName(), scanned)) {
                continue;
            }
            for (JavaClass dependency : injectedTypes(bean)) {
                for (JavaClass provider : beanProvidersOf(dependency, runtimeClasses)) {
                    Set<String> required = isMapper(provider) ? mapperScanned : scanned;
                    if (!covered(provider.getPackageName(), required)) {
                        missing.add(provider.getPackageName() + " <- " + bean.getSimpleName());
                    }
                }
            }
        }
        return missing;
    }

    private static Set<String> unscannedBeanPackages(Class<?> entryPoint, JavaClasses runtimeClasses) {
        Set<String> scanned = componentScanPackages(entryPoint);
        Set<String> mapperScanned = mapperScanPackages(entryPoint);
        Set<String> exceptions = NOT_SCANNED_BY_DESIGN.getOrDefault(entryPoint, Set.of());
        Set<String> unscanned = new TreeSet<>();

        for (JavaClass bean : springBeans(runtimeClasses)) {
            if (bean.isEquivalentTo(entryPoint) || covered(bean.getPackageName(), exceptions)) {
                continue;
            }
            Set<String> required = isMapper(bean) ? mapperScanned : scanned;
            if (!covered(bean.getPackageName(), required)) {
                unscanned.add(bean.getPackageName() + " <- " + bean.getSimpleName());
            }
        }
        return unscanned;
    }

    private static Set<String> componentScanPackages(Class<?> entryPoint) {
        ComponentScan annotation = entryPoint.getAnnotation(ComponentScan.class);
        return annotation == null ? Set.of() : new LinkedHashSet<>(Arrays.asList(annotation.basePackages()));
    }

    private static Set<String> mapperScanPackages(Class<?> entryPoint) {
        MapperScan annotation = entryPoint.getAnnotation(MapperScan.class);
        return annotation == null ? Set.of() : new LinkedHashSet<>(Arrays.asList(annotation.value()));
    }

    private static boolean covered(String packageName, Set<String> scanned) {
        return scanned.stream().anyMatch(p -> packageName.equals(p) || packageName.startsWith(p + "."));
    }

    private static Set<JavaClass> springBeans(JavaClasses classes) {
        return classes.stream()
            .filter(ComponentScanCoverageArchTest::isSpringBean)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static boolean isSpringBean(JavaClass javaClass) {
        return javaClass.isMetaAnnotatedWith(Component.class) || isMapper(javaClass);
    }

    private static boolean isMapper(JavaClass javaClass) {
        return javaClass.isAnnotatedWith(Mapper.class);
    }

    private static List<JavaClass> injectedTypes(JavaClass bean) {
        List<JavaClass> types = new ArrayList<>();
        bean.getFields().forEach(field -> types.addAll(field.getType().getAllInvolvedRawTypes()));
        bean.getConstructors().forEach(constructor ->
            constructor.getParameterTypes().forEach(type -> types.addAll(type.getAllInvolvedRawTypes())));
        return types.stream()
            .filter(t -> t.getPackageName().startsWith("com.xiaozhi"))
            .distinct()
            .toList();
    }

    private static Set<JavaClass> beanProvidersOf(JavaClass type, JavaClasses runtimeClasses) {
        if (isSpringBean(type)) {
            return Set.of(type);
        }
        Set<JavaClass> providers = type.getMethodsWithReturnTypeOfSelf().stream()
            .filter(method -> method.isAnnotatedWith(Bean.class))
            .map(JavaMethod::getOwner)
            .filter(owner -> runtimeClasses.contain(owner.getName()))
            .collect(Collectors.toCollection(LinkedHashSet::new));
        if (type.isInterface()) {
            type.getAllSubclasses().stream()
                .filter(ComponentScanCoverageArchTest::isSpringBean)
                .filter(c -> runtimeClasses.contain(c.getName()))
                .forEach(providers::add);
        }
        return providers;
    }
}
