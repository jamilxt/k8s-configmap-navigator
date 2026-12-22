package com.jamilxt.k8sconfigmap.actions

import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.jamilxt.k8sconfigmap.index.ConfigMapIndexService
import com.jamilxt.k8sconfigmap.index.UsageIndexService

class AddToConfigMapIntegrationTest : LightJavaCodeInsightFixtureTestCase() {

    override fun setUp() {
        super.setUp()
        addSpringStubAnnotations()
    }

    private fun addSpringStubAnnotations() {
        myFixture.addClass(
            """
            package org.springframework.beans.factory.annotation;
            public @interface Value {
                String value();
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.springframework.boot.context.properties;
            public @interface ConfigurationProperties {
                String value() default "";
                String prefix() default "";
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.springframework.core.env;
            public interface Environment {
                String getProperty(String key);
                String getProperty(String key, String defaultValue);
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.springframework.boot.autoconfigure.condition;
            public @interface ConditionalOnProperty {
                String[] value() default {};
                String prefix() default "";
                String[] name() default {};
                String havingValue() default "";
                boolean matchIfMissing() default false;
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.springframework.scheduling.annotation;
            public @interface Scheduled {
                String cron() default "";
                String zone() default "";
                String fixedDelayString() default "";
                String fixedRateString() default "";
                String initialDelayString() default "";
            }
            """.trimIndent()
        )
    }

    private fun checkActionEnabled(): Boolean {
        val action = AddToConfigMapAction()
        val dataContext = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.EDITOR, myFixture.editor)
            .add(CommonDataKeys.PSI_FILE, myFixture.file)
            .build()
        val event = AnActionEvent.createEvent(
            action,
            dataContext,
            null,
            "EditorPopup",
            ActionUiKind.POPUP,
            null
        )
        action.update(event)
        return event.presentation.isEnabledAndVisible
    }

    fun testActionEnabledOnJavaConfigVariablesAndHiddenElsewhere() {
        // 1. Caret directly on the Java field name annotated with @Value
        myFixture.configureByText(
            "OrderService.java",
            """
            import org.springframework.beans.factory.annotation.Value;

            public class OrderService {
                @Value("${'$'}{my.app.connect-timeout:3000}")
                private int time<caret>out;

                private int regularCounter = 0;
            }
            """.trimIndent()
        )
        assertTrue("Expected action enabled on @Value field name", checkActionEnabled())
        val el1 = myFixture.file.findElementAt(myFixture.caretOffset)!!
        val usageIndex = UsageIndexService.getInstance(project)
        assertEquals(listOf("my.app.connect-timeout"), usageIndex.extractKeysAtElement(el1, myFixture.caretOffset))
        assertEquals("3000", usageIndex.extractDefaultValueAtElement(el1, myFixture.caretOffset))

        // 2. Caret on a regular non-config Java field -> must be hidden
        val regularOffset = myFixture.file.text.indexOf("regularCounter") + 2
        myFixture.editor.caretModel.moveToOffset(regularOffset)
        assertFalse("Expected action hidden on non-config field", checkActionEnabled())

        // 3. Caret on a @ConfigurationProperties field with default initializer
        myFixture.configureByText(
            "AppProperties.java",
            """
            import org.springframework.boot.context.properties.ConfigurationProperties;

            @ConfigurationProperties(prefix = "my.app")
            public class AppProperties {
                private int retry<caret>Count = 5;
            }
            """.trimIndent()
        )
        assertTrue("Expected action enabled on @ConfigurationProperties field", checkActionEnabled())
        val el2 = myFixture.file.findElementAt(myFixture.caretOffset)!!
        assertEquals(listOf("my.app.retryCount"), usageIndex.extractKeysAtElement(el2, myFixture.caretOffset))
        assertEquals("5", usageIndex.extractDefaultValueAtElement(el2, myFixture.caretOffset))

        // 4. Caret inside a ConfigMap YAML file -> must be hidden
        myFixture.configureByText(
            "cm.yaml",
            """
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: app-cm
            data:
              MY_<caret>KEY: "val"
            """.trimIndent()
        )
        assertFalse("Expected action hidden inside ConfigMap YAML", checkActionEnabled())
    }

    fun testAddAndUpdateKeyInStandardAndMultiDocConfigMap() {
        myFixture.configureByText(
            "multi-doc.yaml",
            """
            apiVersion: apps/v1
            kind: Deployment
            metadata:
              name: order-service
            spec:
              replicas: 2
            ---
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: order-service-config
              namespace: prod
            data:
              EXISTING_KEY: "old"
            ---
            apiVersion: v1
            kind: Service
            metadata:
              name: order-service
            """.trimIndent()
        )

        val cmIndex = ConfigMapIndexService.getInstance(project)
        val targets = cmIndex.getAllConfigMaps()
        assertEquals(1, targets.size)
        val target = targets.first()
        assertEquals("prod/order-service-config", target.displayName())

        // Add a new key
        val addResult = ConfigMapYamlWriter.addOrUpdateKey(project, target, "MY_APP_CONNECT_TIMEOUT", "3000")
        assertEquals(ConfigMapYamlWriter.WriteStatus.ADDED, addResult.status)
        assertNotNull(addResult.keyValue)
        assertEquals("MY_APP_CONNECT_TIMEOUT", addResult.keyValue!!.keyText)

        val afterAdd = myFixture.file.text
        assertTrue(afterAdd.contains("  EXISTING_KEY: \"old\"\n  MY_APP_CONNECT_TIMEOUT: \"3000\"\n---"))

        // Verify ConfigMapIndexService immediately sees the newly added key via relaxed binding
        val entries = cmIndex.findEntriesByKey("my.app.connect-timeout")
        assertEquals(1, entries.size)
        assertEquals("3000", entries.first().valuePreview)

        // Update existing key
        val updatedTarget = cmIndex.getAllConfigMaps().first()
        val updateResult = ConfigMapYamlWriter.addOrUpdateKey(project, updatedTarget, "EXISTING_KEY", "new \"quoted\" val")
        assertEquals(ConfigMapYamlWriter.WriteStatus.UPDATED, updateResult.status)
        assertTrue(myFixture.file.text.contains("""  EXISTING_KEY: "new \"quoted\" val""""))
    }

    fun testAddKeyToEmptyOrMissingDataConfigMaps() {
        myFixture.addFileToProject(
            "k8s/empty-data.yaml",
            """
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: empty-data-cm
            data: {}
            """.trimIndent()
        )
        myFixture.addFileToProject(
            "k8s/no-data.yaml",
            """
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: no-data-cm
            """.trimIndent()
        )

        val cmIndex = ConfigMapIndexService.getInstance(project)
        val targets = cmIndex.getAllConfigMaps().associateBy { it.name }
        assertEquals(2, targets.size)

        val r1 = ConfigMapYamlWriter.addOrUpdateKey(project, targets.getValue("empty-data-cm"), "NEW_KEY_1", "v1")
        assertEquals(ConfigMapYamlWriter.WriteStatus.ADDED, r1.status)
        assertEquals(1, cmIndex.findEntriesByKey("new.key.1").size)

        val r2 = ConfigMapYamlWriter.addOrUpdateKey(project, targets.getValue("no-data-cm"), "NEW_KEY_2", "v2")
        assertEquals(ConfigMapYamlWriter.WriteStatus.ADDED, r2.status)
        assertEquals(1, cmIndex.findEntriesByKey("new.key.2").size)
    }

    fun testAddGutterIconShownOnlyForMissingPropertiesAndSwitchesAfterAdd() {
        myFixture.addFileToProject(
            "k8s/app-cm.yaml",
            """
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: app-cm
            data:
              EXISTING_TIMEOUT: "1000"
            """.trimIndent()
        )

        myFixture.configureByText(
            "FeatureService.java",
            """
            import org.springframework.beans.factory.annotation.Value;

            public class FeatureService {
                @Value("${'$'}{existing.timeout:500}")
                private int existing<caret>Timeout;

                @Value("${'$'}{missing.feature.flag:true}")
                private boolean missingFlag;
            }
            """.trimIndent()
        )

        // Existing property -> context menu hidden (already exists in all ConfigMaps)
        assertFalse("Expected context menu hidden when property already exists in all ConfigMaps", checkActionEnabled())

        // Missing property -> context menu enabled
        val missingOffset = myFixture.file.text.indexOf("missingFlag") + 2
        myFixture.editor.caretModel.moveToOffset(missingOffset)
        assertTrue("Expected context menu enabled on missing property", checkActionEnabled())

        // Verify gutter icons: existing gets Navigate tooltip, missing gets Add '+' tooltip
        val gutters = myFixture.findAllGutters()
        val tooltips = gutters.mapNotNull { it.tooltipText }
        assertTrue(
            "Expected Navigate gutter icon for existing property, got: $tooltips",
            tooltips.any { it.startsWith("Navigate to K8s ConfigMap") && it.contains("EXISTING_TIMEOUT") }
        )
        assertTrue(
            "Expected Add '+' gutter icon for missing property, got: $tooltips",
            tooltips.any { it == "Add 'MISSING_FEATURE_FLAG' to K8s ConfigMap..." }
        )
        assertFalse(
            "Existing property must NOT show Add '+' gutter icon",
            tooltips.any { it.contains("Add 'EXISTING_TIMEOUT'") }
        )

        // Add the missing property to ConfigMap -> '+' icon should turn into Navigate icon
        val cmTarget = ConfigMapIndexService.getInstance(project).getAllConfigMaps().first()
        ConfigMapYamlWriter.addOrUpdateKey(project, cmTarget, "MISSING_FEATURE_FLAG", "true")

        val updatedTooltips = myFixture.findAllGutters().mapNotNull { it.tooltipText }
        assertFalse(
            "Expected Add '+' gutter icon to disappear after adding property, got: $updatedTooltips",
            updatedTooltips.any { it.startsWith("Add '") }
        )
        assertTrue(
            "Expected Navigate gutter icon for newly added property, got: $updatedTooltips",
            updatedTooltips.any { it.contains("MISSING_FEATURE_FLAG") && it.startsWith("Navigate to K8s ConfigMap") }
        )
    }

    fun testAddKeyPlacesAfterMatchingPropertyGroupAndPreservesInlineComments() {
        val cmFile = myFixture.configureByText(
            "grouped-cm.yaml",
            """
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: grouped-config
            data:
              # Database
              SPRING_DATASOURCE_URL: "jdbc:postgresql://db:5432/app"
              SPRING_DATASOURCE_USERNAME: "app"

              # QMS URLs
              URL_QMS_RTV_DELETE: "http://qms/rtv/delete"
              URL_QMS_EXPERT_LEVEL: "http://qms/expert-level"
              URL_QMS_EXPERT_LEVEL_MAP: "http://qms/expert-level/map"
              URL_QMS_CIRCLE: "http://qms/circle" # circle endpoint

              # Payment
              PAYMENT_GATEWAY_URL: "https://pay.example.com"
              PAYMENT_TIMEOUT: "3000"
            """.trimIndent()
        )

        val cmIndex = ConfigMapIndexService.getInstance(project)

        // 1. Deep subgroup match -> right after URL_QMS_EXPERT_LEVEL_MAP (common prefix length 5)
        ConfigMapYamlWriter.addOrUpdateKey(
            project,
            cmIndex.getAllConfigMaps().first(),
            "URL_QMS_EXPERT_LEVEL_MAP_DELETE",
            "http://qms/expert-level/map/delete"
        )
        assertTrue(
            "Expected URL_QMS_EXPERT_LEVEL_MAP_DELETE right after URL_QMS_EXPERT_LEVEL_MAP, got:\n${cmFile.text}",
            cmFile.text.contains(
                "  URL_QMS_EXPERT_LEVEL_MAP: \"http://qms/expert-level/map\"\n" +
                    "  URL_QMS_EXPERT_LEVEL_MAP_DELETE: \"http://qms/expert-level/map/delete\"\n" +
                    "  URL_QMS_CIRCLE: \"http://qms/circle\" # circle endpoint"
            )
        )

        // 2. Group-end match with inline comment -> right after URL_QMS_CIRCLE without splitting comment
        ConfigMapYamlWriter.addOrUpdateKey(
            project,
            cmIndex.getAllConfigMaps().first(),
            "URL_QMS_PARTNER_TYPE",
            "http://qms/partner-type"
        )
        assertTrue(
            "Expected URL_QMS_PARTNER_TYPE right after URL_QMS_CIRCLE preserving inline comment, got:\n${cmFile.text}",
            cmFile.text.contains(
                "  URL_QMS_CIRCLE: \"http://qms/circle\" # circle endpoint\n" +
                    "  URL_QMS_PARTNER_TYPE: \"http://qms/partner-type\"\n"
            )
        )

        // 3. Single-token prefix match -> right after PAYMENT_TIMEOUT
        ConfigMapYamlWriter.addOrUpdateKey(
            project,
            cmIndex.getAllConfigMaps().first(),
            "PAYMENT_RETRY_COUNT",
            "3"
        )
        assertTrue(
            "Expected PAYMENT_RETRY_COUNT right after PAYMENT_TIMEOUT, got:\n${cmFile.text}",
            cmFile.text.contains(
                "  PAYMENT_TIMEOUT: \"3000\"\n" +
                    "  PAYMENT_RETRY_COUNT: \"3\""
            )
        )

        // 4. Unrelated key -> appended at the very end of data:
        ConfigMapYamlWriter.addOrUpdateKey(
            project,
            cmIndex.getAllConfigMaps().first(),
            "REDIS_HOST",
            "redis.internal"
        )
        assertTrue(
            "Expected REDIS_HOST appended at the bottom, got:\n${cmFile.text}",
            cmFile.text.trimEnd().endsWith(
                "  PAYMENT_RETRY_COUNT: \"3\"\n" +
                    "  REDIS_HOST: \"redis.internal\""
            )
        )
    }

    fun testAddToConfigMapEnabledForConditionalOnPropertyAndScheduled() {
        myFixture.addFileToProject(
            "k8s/app-cm.yaml",
            """
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: app-cm
            data:
              EXISTING_KEY: "1"
            """.trimIndent()
        )

        myFixture.configureByText(
            "ScheduledFeature.java",
            """
            import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
            import org.springframework.scheduling.annotation.Scheduled;

            @ConditionalOnProperty(prefix = "feature.sync", name = "ena<caret>bled", havingValue = "true")
            public class ScheduledFeature {
                @Scheduled(cron = "${'$'}{sync.job.cron:0 */5 * * * *}")
                public void runSync() {}
            }
            """.trimIndent()
        )

        val usageIndex = UsageIndexService.getInstance(project)

        assertTrue("Expected action enabled on @ConditionalOnProperty", checkActionEnabled())
        val condEl = myFixture.file.findElementAt(myFixture.caretOffset)!!
        assertEquals(listOf("feature.sync.enabled"), usageIndex.extractKeysAtElement(condEl, myFixture.caretOffset))
        assertEquals("true", usageIndex.extractDefaultValueAtElement(condEl, myFixture.caretOffset))

        val schedOffset = myFixture.file.text.indexOf("sync.job.cron") + 3
        myFixture.editor.caretModel.moveToOffset(schedOffset)
        assertTrue("Expected action enabled on @Scheduled", checkActionEnabled())
        val schedEl = myFixture.file.findElementAt(schedOffset)!!
        assertEquals(listOf("sync.job.cron"), usageIndex.extractKeysAtElement(schedEl, schedOffset))
        assertEquals("0 */5 * * * *", usageIndex.extractDefaultValueAtElement(schedEl, schedOffset))

        val tooltips = myFixture.findAllGutters().mapNotNull { it.tooltipText }
        assertTrue(
            "Expected Add '+' gutter icon for FEATURE_SYNC_ENABLED, got: $tooltips",
            tooltips.any { it == "Add 'FEATURE_SYNC_ENABLED' to K8s ConfigMap..." }
        )
        assertTrue(
            "Expected Add '+' gutter icon for SYNC_JOB_CRON, got: $tooltips",
            tooltips.any { it == "Add 'SYNC_JOB_CRON' to K8s ConfigMap..." }
        )
    }

    fun testAddToConfigMapEnabledForKnownPlaceholderAnnotationsAndDisabledForUnknown() {
        myFixture.addClass(
            """
            package org.springframework.kafka.annotation;
            public @interface KafkaListener {
                String[] topics() default {};
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package com.example;
            public @interface CustomNote {
                String value();
            }
            """.trimIndent()
        )
        myFixture.addFileToProject(
            "k8s/app-cm.yaml",
            """
            apiVersion: v1
            kind: ConfigMap
            metadata:
              name: app-cm
            data:
              EXISTING_KEY: "1"
            """.trimIndent()
        )

        myFixture.configureByText(
            "ListenerService.java",
            """
            import com.example.CustomNote;
            import org.springframework.kafka.annotation.KafkaListener;

            public class ListenerService {
                @KafkaListener(topics = "${'$'}{kafka.missing.topic:orders}")
                public void consume() {}

                @CustomNote("${'$'}{not.a.config.key}")
                public void documented() {}
            }
            """.trimIndent()
        )

        // Known annotation (@KafkaListener) -> enabled with default value
        val kafkaOffset = myFixture.file.text.indexOf("kafka.missing.topic") + 3
        myFixture.editor.caretModel.moveToOffset(kafkaOffset)
        assertTrue("Expected Add action enabled on @KafkaListener", checkActionEnabled())
        val usageIndex = UsageIndexService.getInstance(project)
        val kafkaEl = myFixture.file.findElementAt(kafkaOffset)!!
        assertEquals("orders", usageIndex.extractDefaultValueAtElement(kafkaEl, kafkaOffset))

        // Unknown annotation (@CustomNote) -> disabled (no noisy Add action or '+' gutter)
        val customOffset = myFixture.file.text.indexOf("not.a.config.key") + 3
        myFixture.editor.caretModel.moveToOffset(customOffset)
        assertFalse("Expected Add action disabled on unknown @CustomNote annotation", checkActionEnabled())

        val tooltips = myFixture.findAllGutters().mapNotNull { it.tooltipText }
        assertEquals(listOf("Add 'KAFKA_MISSING_TOPIC' to K8s ConfigMap..."), tooltips)
    }
}
