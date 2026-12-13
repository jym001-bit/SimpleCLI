package com.simplecli.skill;

import com.simplecli.agent.ToolExecutionResult;
import com.simplecli.tool.LoadedSkillMessages;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.agent.ToolInvocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NotionKnowledgeOrganizerIntegrationTest {

    @Test
    void projectSkillRoutesToVisualGuideAndReferenceCanBeRead(@TempDir Path tempDir) {
        // 这个测试的数据源是仓库根被跟踪的 .simplecli/skills/；聚合工程下测试工作目录是模块目录，
        // 向上找到仓库根，让 Skill 发现和 ToolRegistry 的项目根都和迁移前（工作目录=仓库根）一致。
        Path repoRoot = repoRootWithProjectSkills();
        Path projectSkills = repoRoot.resolve(".simplecli").resolve("skills").normalize();
        SkillRegistry skills = new SkillRegistry(null, null, projectSkills,
                new SkillStateStore(tempDir.resolve("skills.json")));
        skills.reload();

        Skill skill = skills.findSkill("notion-knowledge-organizer");
        assertNotNull(skill, "项目级 Skill 应被发现");
        assertEquals(Skill.Source.PROJECT, skill.source());
        assertTrue(skills.warnings().isEmpty(), skills.warnings().toString());
        String index = SkillIndexFormatter.format(skills.enabledSkills());
        assertTrue(index.contains("notion-knowledge-organizer"));
        assertTrue(index.contains("Notion 笔记、知识库"), index);

        ToolRegistry tools = new ToolRegistry();
        tools.setProjectPath(repoRoot.toString());
        tools.setSkillRegistry(skills);
        List<ToolExecutionResult> untrusted = tools.executeTools(List.of(
                new ToolInvocation("load-1", "load_skill", "{\"name\":\"notion-knowledge-organizer\"}")));
        assertTrue(untrusted.get(0).result().contains("尚未被用户信任"));
        assertEquals("", LoadedSkillMessages.from(untrusted, skills));

        skills.trust(skill);
        List<ToolExecutionResult> loaded = tools.executeTools(List.of(
                new ToolInvocation("load-2", "load_skill", "{\"name\":\"notion-knowledge-organizer\"}")));
        String injected = LoadedSkillMessages.from(loaded, skills);
        assertTrue(injected.contains("## 工作模型"), injected);
        assertTrue(injected.contains("references/visual-study-page.md"), injected);
        assertFalse(injected.contains("正文过长已截断"), injected);

        String visualGuide = tools.executeTool("load_skill",
                "{\"name\":\"notion-knowledge-organizer\",\"file\":\"references/visual-study-page.md\"}");
        assertTrue(visualGuide.contains("先修正前两屏的阅读路径"), visualGuide);
        assertTrue(visualGuide.contains("回读确认图片"), visualGuide);
    }

    /** 从当前工作目录向上找带项目级 Skill 的仓库根；找不到时退回当前目录，让失败信息仍然指向工作目录。 */
    private static Path repoRootWithProjectSkills() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve(".simplecli/skills/notion-knowledge-organizer"))) {
                return dir;
            }
        }
        return Path.of("").toAbsolutePath();
    }
}
