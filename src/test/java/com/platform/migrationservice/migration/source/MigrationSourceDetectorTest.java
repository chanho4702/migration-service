package com.platform.migrationservice.migration.source;

import com.platform.migrationservice.fixture.synthetic.SyntheticConfluenceArchive;
import com.platform.migrationservice.fixture.synthetic.SyntheticNotionExport;
import com.platform.migrationservice.migration.model.MigrationProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** W0 — 지원 원본 판별기. 모르는 원본은 일부만 옮기지 않고 시작 전에 막는다. */
class MigrationSourceDetectorTest {

    @TempDir Path dir;
    private final MigrationSourceDetector detector = new MigrationSourceDetector();

    @Test
    void 컨플루언스_XML_백업을_알아보고_빌드_번호를_읽는다() throws Exception {
        Path zip = dir.resolve("site.zip");
        SyntheticConfluenceArchive.write(zip, SyntheticConfluenceArchive.Spec.small(1));

        SourceFingerprint fingerprint = detector.detect(zip);

        assertThat(fingerprint.supported()).isTrue();
        assertThat(fingerprint.provider()).isEqualTo(MigrationProvider.CONFLUENCE_ARCHIVE);
        assertThat(fingerprint.details()).containsEntry("buildNumber", "9012").containsEntry("cloud", "false");
    }

    @Test
    void Cloud_백업은_cloud로_표시한다() throws Exception {
        Path zip = dir.resolve("cloud.zip");
        var spec = new SyntheticConfluenceArchive.Spec(2, 1, 3, 0, 0, SyntheticConfluenceArchive.DEFAULT_SIZES, 0, true);
        SyntheticConfluenceArchive.write(zip, spec);

        assertThat(detector.detect(zip).details()).containsEntry("cloud", "true");
    }

    @Test
    void 노션_HTML은_지원하고_Markdown은_다시_내보내라고_막는다() throws Exception {
        var html = SyntheticNotionExport.write(dir.resolve("html"), SyntheticNotionExport.Spec.small(3));
        var md = SyntheticNotionExport.write(dir.resolve("md"),
                new SyntheticNotionExport.Spec(3, 5, 1, 2, 0, 0, 1, true));

        SourceFingerprint ok = detector.detect(html.parts().get(0));
        SourceFingerprint refused = detector.detect(md.parts().get(0));

        assertThat(ok.supported()).isTrue();
        assertThat(ok.provider()).isEqualTo(MigrationProvider.NOTION_EXPORT);
        assertThat(refused.supported()).isFalse();
        assertThat(refused.reason()).contains("HTML로 다시 내보내세요");
    }

    @Test
    void zip이_아니거나_모르는_내용이면_막는다() throws Exception {
        Path text = Files.writeString(dir.resolve("notes.zip"), "not a zip");
        assertThat(detector.detect(text).format()).isEqualTo("NOT_ZIP");
        assertThat(detector.detect(dir).format()).isEqualTo("DIRECTORY");
        assertThat(detector.detect(dir.resolve("none.zip")).supported()).isFalse();
    }

    @Test
    void 마운트_루트_밖은_경로_탐색으로_막는다() throws Exception {
        Path root = Files.createDirectories(dir.resolve("root"));
        Files.writeString(root.resolve("ok.zip"), "x");
        Files.writeString(dir.resolve("secret.zip"), "x");
        MigrationSourcePaths paths = new MigrationSourcePaths(root.toString());

        assertThat(paths.resolve("ok.zip")).isEqualTo(root.resolve("ok.zip").toRealPath());
        assertThat(paths.resolve("/ok.zip")).isEqualTo(root.resolve("ok.zip").toRealPath());
        assertThatThrownBy(() -> paths.resolve("../secret.zip")).hasMessage(MigrationSourcePaths.OUTSIDE_ROOT);
        assertThatThrownBy(() -> paths.resolve("missing.zip")).isInstanceOf(IllegalArgumentException.class);
    }
}
