package com.xiaozhi.support;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

import java.util.List;

/**
 * 全仓生产类（不含测试类）的类图。同一个测试进程里的架构测试共用这一份，
 * 按需取模块子集；导入结果只读，共用互不影响。
 */
public final class ProductionClasses {

    /** 按依赖顺序排的五个模块，xiaozhi- 后面的那段 */
    public static final List<String> MODULES = List.of("common", "service", "ai", "dialogue", "server");

    private ProductionClasses() {
    }

    public static JavaClasses all() {
        return Imported.ALL;
    }

    /** 编译产物落在这几个模块里的类；模块名取 {@link #MODULES} 里的 */
    public static JavaClasses inModules(String... modules) {
        List<String> wanted = List.of(modules);
        return all().that(DescribedPredicate.describe("落在 xiaozhi-" + String.join("/", modules) + " 模块",
            javaClass -> wanted.contains(moduleOf(javaClass))));
    }

    /** 按编译产物路径认模块，认不出返回 null；communication、utils 这些包横跨多个模块，按包名认不全 */
    public static String moduleOf(JavaClass javaClass) {
        String location = javaClass.getSource().map(source -> source.getUri().toString()).orElse("");
        return MODULES.stream().filter(module -> location.contains("/xiaozhi-" + module + "/target/")).findFirst().orElse(null);
    }

    /** 第一次用到时才导入 */
    private static final class Imported {

        static final JavaClasses ALL = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.xiaozhi");
    }
}
