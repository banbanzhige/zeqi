import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** 在验签和哈希校验之后检查实际发布产物。只读压缩包，不解压或执行包内代码。 */
class CheckReleaseDiagnostics {
    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("需要版本号、便携包、热更新包");
        checkPackage(Path.of(args[1]), args[0], "ZeQi-Portable-Full/");
        checkPackage(Path.of(args[2]), args[0], "");
        System.out.println("DIAGNOSTICS_CHECK_OK " + args[0]);
    }

    private static void checkPackage(Path path, String version, String prefix) throws IOException {
        String allowedTemplate = prefix + "app/template/zeqi.db";
        try (ZipFile zip = new ZipFile(path.toFile())) {
            ZipEntry app = null;
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName().replace('\\', '/');
                checkName(name, allowedTemplate);
                if (prefix.isEmpty() && !entry.isDirectory()) {
                    if (isForbiddenBundleNativeFile(name)) {
                        throw new IOException("跨平台热更新包混入散落原生二进制或安装包文件 " + name);
                    }
                    if (!name.equalsIgnoreCase("app/zeqi.jar")) {
                        byte[] header = new byte[8];
                        int headerLen = readHeader(zip.getInputStream(entry), header);
                        if (isNativeBinaryMagic(header, headerLen)) {
                            throw new IOException("跨平台热更新包非 JAR 文件命中原生可执行魔数 " + name);
                        }
                    }
                }
                if (name.equals(prefix + "app/zeqi.jar")) {
                    if (app != null) throw new IOException("应用 JAR 重复");
                    app = entry;
                }
            }
            if (app == null) throw new IOException("缺少应用 JAR " + path.getFileName());
            try (ZipInputStream jar = new ZipInputStream(zip.getInputStream(app))) {
                boolean hasPolicy = false;
                boolean hasBuild = false;
                for (ZipEntry entry; (entry = jar.getNextEntry()) != null;) {
                    String name = entry.getName().replace('\\', '/');
                    checkName(name, null);
                    if (!entry.isDirectory() && name.startsWith("BOOT-INF/lib/") && name.endsWith(".jar")) {
                        auditNestedJarNativeLibs(name, jar);
                    } else if (!entry.isDirectory() && isNativeLibraryName(name)) {
                        throw new IOException("应用 JAR 顶层混入未批准的原生动态库 " + name);
                    }
                    if (name.equals("BOOT-INF/classes/com/zeqi/application/diagnostics/DiagnosticMode.class")) {
                        hasPolicy = true;
                    }
                    if (name.equals("META-INF/build-info.properties") ||
                            name.equals("BOOT-INF/classes/META-INF/build-info.properties")) {
                        var build = new Properties();
                        build.load(jar);
                        if (hasBuild || !version.equals(build.getProperty("build.version"))) {
                            throw new IOException("诊断模式依赖的构建版本重复或与发布版本不一致");
                        }
                        hasBuild = true;
                    }
                }
                if (!hasBuild || !hasPolicy) throw new IOException("应用缺少构建版本或诊断分级逻辑");
            }
        }
    }

    static void checkName(String name, String allowedTemplatePath) throws IOException {
        String normalized = name.replace('\\', '/');
        String lower = "/" + normalized.toLowerCase(Locale.ROOT);
        boolean isAllowedTemplate = allowedTemplatePath != null
                && normalized.equalsIgnoreCase(allowedTemplatePath);
        boolean isDatabaseArtifact = lower.matches(".*\\.(?:db|db-wal|db-shm|db-journal|sqlite|sqlite3)$");
        if (lower.matches(".*/(?:tests?|fixtures?|test-data|testdata|qa|__tests__)/.*")
                || lower.matches(".*/(?:delivery-history\\.json|zeqi-diagnostics-.*\\.zip|zeqipatch\\.ps1|\\.env(?:\\.[^/]+)?|.*\\.log)$")
                || lower.endsWith("/diagnostics/mode.txt")
                || (isDatabaseArtifact && !isAllowedTemplate)
                || lower.matches(".*/[^/]*(?:tests?|testcase)(?:\\$[^/]*)?\\.class$")
                || lower.matches(".*/[^/]+\\.(?:test|spec)\\.[jt]sx?$")) {
            throw new IOException("发布包混入测试或本机诊断文件 " + name);
        }
    }

    private static boolean isForbiddenBundleNativeFile(String normalized) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        return lower.endsWith(".dylib")
                || lower.endsWith(".so")
                || lower.endsWith(".dll")
                || lower.endsWith(".exe")
                || lower.endsWith(".node")
                || lower.endsWith(".pdb")
                || lower.endsWith(".framework")
                || lower.endsWith(".app")
                || lower.endsWith(".pkg")
                || lower.endsWith(".dmg")
                || lower.endsWith(".o")
                || lower.endsWith(".a")
                || lower.endsWith(".jnilib");
    }

    private static int readHeader(java.io.InputStream in, byte[] buf) throws IOException {
        try (in) {
            int offset = 0;
            while (offset < buf.length) {
                int n = in.read(buf, offset, buf.length - offset);
                if (n < 0) break;
                offset += n;
            }
            return offset;
        }
    }

    /** 与 Rust verify.rs::is_native_binary_magic 保持一致：拦截 Mach-O / Fat / ELF / PE，不误杀 .sh/.ps1/.wasm/xdg-open。 */
    private static boolean isNativeBinaryMagic(byte[] h, int len) {
        if (len >= 2 && (h[0] & 0xFF) == 0x4D && (h[1] & 0xFF) == 0x5A) {
            return true;
        }
        if (len < 4) {
            return false;
        }
        int b0 = h[0] & 0xFF, b1 = h[1] & 0xFF, b2 = h[2] & 0xFF, b3 = h[3] & 0xFF;
        if ((b0 == 0x7F && b1 == 'E' && b2 == 'L' && b3 == 'F')
                || (b0 == 0xFE && b1 == 0xED && b2 == 0xFA && (b3 == 0xCE || b3 == 0xCF))
                || ((b0 == 0xCE || b0 == 0xCF) && b1 == 0xFA && b2 == 0xED && b3 == 0xFE)
                || (b0 == 0xBE && b1 == 0xBA && b2 == 0xFE && b3 == 0xCA)) {
            return true;
        }
        if (b0 == 0xCA && b1 == 0xFE && b2 == 0xBA && b3 == 0xBE && len >= 8) {
            long nfatArch = ((long) (h[4] & 0xFF) << 24)
                    | ((long) (h[5] & 0xFF) << 16)
                    | ((long) (h[6] & 0xFF) << 8)
                    | (long) (h[7] & 0xFF);
            return nfatArch >= 1 && nfatArch <= 20;
        }
        return false;
    }

    private static boolean isNativeLibraryName(String normalized) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        return lower.endsWith(".dylib")
                || lower.endsWith(".so")
                || lower.endsWith(".dll")
                || lower.endsWith(".jnilib");
    }

    /**
     * 审计嵌套依赖 JAR 内的原生动态库：仅白名单放行 sqlite-jdbc 自带的 org/sqlite/native/*，
     * 防止无意引入新的原生依赖导致跨端热更在旧壳/不同架构 Mac 上隐性失效。
     */
    private static void auditNestedJarNativeLibs(String nestedJarPath, ZipInputStream outerJar) throws IOException {
        boolean isSqliteJdbc = nestedJarPath.matches("^BOOT-INF/lib/sqlite-jdbc-[^/]+\\.jar$");
        ZipInputStream nested = new ZipInputStream(new java.io.FilterInputStream(outerJar) {
            @Override
            public void close() {
                // 不关闭外层 JAR 流
            }
        });
        for (ZipEntry inner; (inner = nested.getNextEntry()) != null;) {
            if (inner.isDirectory()) continue;
            String innerName = inner.getName().replace('\\', '/');
            if (!isNativeLibraryName(innerName)) continue;
            if (!isSqliteJdbc || !innerName.startsWith("org/sqlite/native/")) {
                throw new IOException("应用 JAR 包含白名单外原生动态库（请核查跨端热更兼容性或抬高 minMacShellVersion）: "
                        + nestedJarPath + " -> " + innerName);
            }
        }
    }
}
