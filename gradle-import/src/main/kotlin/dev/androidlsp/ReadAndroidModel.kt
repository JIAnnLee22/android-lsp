package dev.androidlsp

import com.android.builder.model.v2.ide.LibraryType
import com.android.builder.model.v2.ide.ProjectType
import com.android.builder.model.v2.ide.SourceProvider
import com.android.builder.model.v2.ide.SyncIssue
import com.android.builder.model.v2.models.AndroidDsl
import com.android.builder.model.v2.models.AndroidProject
import com.android.builder.model.v2.models.BasicAndroidProject
import com.android.builder.model.v2.models.ModelBuilderParameter
import com.android.builder.model.v2.models.ProjectSyncIssues
import com.android.builder.model.v2.models.VariantDependenciesFlatList
import org.gradle.tooling.BuildAction
import org.gradle.tooling.BuildController
import java.io.File
import java.io.Serializable
import java.nio.file.Path

/** Runs inside Gradle. Transfer only strings and lists, never Gradle/AGP objects. */
internal class ReadAndroidModel(private val variant: String) : BuildAction<ImportedCompilation> {
    override fun execute(controller: BuildController): ImportedCompilation {
        val apps = controller.buildModel.projects.mapNotNull { project ->
            val basic = controller.findModel(project, BasicAndroidProject::class.java)
            if (basic?.projectType == ProjectType.APPLICATION) project to basic else null
        }
        check(apps.size == 1) {
            "Expected one Android application in the root build; found ${apps.map { it.first.path }}"
        }
        val (project, basic) = apps.single()
        val selected = basic.variants.singleOrNull { it.name == variant }
            ?: error("Variant '$variant' not found in ${project.path}; available: ${basic.variants.map { it.name }}")
        val android = controller.getModel(project, AndroidProject::class.java)
        val artifact = android.variants.single { it.name == variant }.mainArtifact
        val dsl = controller.getModel(project, AndroidDsl::class.java)
        val deps = controller.getModel(project, VariantDependenciesFlatList::class.java, ModelBuilderParameter::class.java) {
            it.variantName = variant
            it.dontBuildRuntimeClasspath = true
            it.additionalArtifactsInModel = false
        }

        // Android overlays: main < individual flavors (last dimension first) < combined
        // flavor < build type < variant. Directories within one source set share priority.
        val providers = buildList<SourceProvider> {
            basic.mainSourceSet?.sourceProvider?.let(::add)
            val flavors = basic.productFlavorSourceSets.mapNotNull { it.sourceProvider }.associateBy { it.name }
            selected.productFlavors.asReversed().mapNotNullTo(this) { flavors[it] }
            selected.mainArtifact.multiFlavorSourceProvider?.let(::add)
            basic.buildTypeSourceSets.firstOrNull { it.sourceProvider?.name == selected.buildType }?.sourceProvider?.let(::add)
            selected.mainArtifact.variantSourceProvider?.let(::add)
        }
        val issues = mutableListOf<String>()
        val classpath = basic.bootClasspath.toMutableList()
        if (classpath.isEmpty()) issues += "AGP did not report an Android boot classpath"
        for (key in deps.mainArtifact.compileDependencies) {
            val library = deps.libraries[key]
            val jars = when (library?.type) {
                LibraryType.ANDROID_LIBRARY -> library.androidLibraryData?.compileJarFiles.orEmpty()
                LibraryType.JAVA_LIBRARY -> listOfNotNull(library.artifact)
                LibraryType.NO_ARTIFACT_FILE, LibraryType.RELOCATED -> continue
                else -> emptyList() // Project edges are not represented by Compilation.
            }
            if (jars.isEmpty()) issues += "No compile jars imported for dependency $key"
            classpath.addAll(jars)
        }
        for (unresolved in deps.mainArtifact.unresolvedDependencies) {
            issues += "Unresolved dependency ${unresolved.name}: ${unresolved.cause ?: "no details from Gradle"}"
        }
        for (issue in controller.getModel(project, ProjectSyncIssues::class.java).syncIssues) {
            val severity = if (issue.severity == SyncIssue.SEVERITY_ERROR) "error" else "warning"
            issues += "AGP $severity ${issue.type}: ${issue.message}"
        }
        return ImportedCompilation(
            variant = selected.name,
            namespace = android.namespace,
            applicationId = artifact.applicationId,
            compileSdk = dsl.compileTarget,
            sources = providers.flatMap { it.javaDirectories + it.kotlinDirectories }.pathStrings(),
            resources = providers.flatMap { it.resDirectories.orEmpty() }.pathStrings(lastWins = true),
            classpath = classpath.pathStrings(),
            issues = issues,
            generatedSources = artifact.generatedSourceFolders.pathStrings(),
        )
    }

    private fun Iterable<File>.pathStrings(lastWins: Boolean = false): List<String> {
        val paths = map { it.toPath().toAbsolutePath().normalize().toString() }
        return if (lastWins) paths.asReversed().distinct().asReversed().toList() else paths.distinct()
    }
}

internal data class ImportedCompilation(
    val variant: String,
    val namespace: String?,
    val applicationId: String?,
    val compileSdk: String?,
    val sources: List<String>,
    val resources: List<String>,
    val classpath: List<String>,
    val issues: List<String>,
    val generatedSources: List<String>,
) : Serializable {
    fun toCompilation(): Compilation = Compilation(
        variant, namespace, applicationId, compileSdk, sources.map(Path::of), resources.map(Path::of),
        classpath.map(Path::of), issues, generatedSources.map(Path::of),
    )
}
