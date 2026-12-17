package com.xrsearch.build;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/** P1-11：发布物必须内嵌本项目 GPLv3、第三方声明及 H2/MySQL 驱动许可文本。 */
class LicenseComplianceTest {

    private static String readResource(String name) throws Exception {
        InputStream in = LicenseComplianceTest.class.getResourceAsStream("/" + name);
        assertNotNull(in, "classpath 缺少资源: " + name + "（检查 pom.xml resources 与构建脚本 stage）");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(text.trim().length() > 100, "许可文本过短或为空: " + name);
            return text;
        } finally {
            in.close();
        }
    }

    @Test
    void gplAndThirdPartyNoticesAreEmbedded() throws Exception {
        String gpl = readResource("LICENSE");
        assertTrue(gpl.contains("GNU GENERAL PUBLIC LICENSE"), "根 LICENSE 应为 GPLv3 正文");
        assertTrue(gpl.contains("Version 3"), "根 LICENSE 应为 GPLv3");
        String notices = readResource("THIRD_PARTY_NOTICES");
        assertTrue(notices.contains("XrSearch"));
        assertTrue(notices.toLowerCase(java.util.Locale.ROOT).contains("h2"));
        assertTrue(notices.toLowerCase(java.util.Locale.ROOT).contains("connector/j"));
    }

    @Test
    void h2AndMysqlLicenseTextsAreEmbedded() throws Exception {
        String h2 = readResource("licenses/LICENSE-H2.txt");
        assertTrue(h2.contains("MPL 2.0") || h2.contains("Mozilla Public License"), "H2 许可文本必须可读");
        assertTrue(h2.contains("EPL 1.0") || h2.contains("Eclipse Public License"));
        String mysql = readResource("licenses/LICENSE-MYSQL-CONNECTOR-J.txt");
        assertTrue(mysql.contains("MySQL Connector/J"));
        assertTrue(mysql.toLowerCase(java.util.Locale.ROOT).contains("licensing"), "MySQL 许可文本必须可读");
    }

    @Test
    void sourceLicenseFilesAndPomResourceRulesExist() throws Exception {
        Path root = Paths.get(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        for (String relative : new String[]{"LICENSE", "THIRD_PARTY_NOTICES",
                "licenses/LICENSE-H2.txt", "licenses/LICENSE-MYSQL-CONNECTOR-J.txt"}) {
            Path file = root.resolve(relative);
            assertTrue(Files.isRegularFile(file) && Files.size(file) > 100, "仓库缺少 " + relative);
        }
        String pom = new String(Files.readAllBytes(root.resolve("pom.xml")), StandardCharsets.UTF_8);
        assertTrue(pom.contains("<include>LICENSE</include>"));
        assertTrue(pom.contains("<include>THIRD_PARTY_NOTICES</include>"));
        assertTrue(pom.contains("<include>LICENSE-H2.txt</include>"));
        assertTrue(pom.contains("<include>LICENSE-MYSQL-CONNECTOR-J.txt</include>"));
        String build = new String(Files.readAllBytes(root.resolve("build.sh")), StandardCharsets.UTF_8);
        assertTrue(build.contains("THIRD_PARTY_NOTICES") && build.contains("licenses"),
                "build.sh 必须把许可文件复制进发布 JAR");
    }
}
