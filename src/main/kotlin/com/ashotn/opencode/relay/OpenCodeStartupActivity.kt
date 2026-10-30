package com.ashotn.opencode.relay

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer

class OpenCodeStartupActivity : ProjectActivity, DumbAware {

    override suspend fun execute(project: Project) {
        project.basePath?.let { directory ->
            Disposer.register(project, OpenCodeFileSync(project, directory = directory))
        }
        OpenCodePlugin.getInstance(project).resolveExecutable()
    }
}
