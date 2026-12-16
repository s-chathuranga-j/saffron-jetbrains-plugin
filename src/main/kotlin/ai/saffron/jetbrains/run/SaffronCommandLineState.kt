package ai.saffron.jetbrains.run

import com.intellij.execution.ExecutionException
import com.intellij.execution.RunCanceledByUserException
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment

class SaffronCommandLineState(
    private val configuration: SaffronRunConfiguration,
    environment: ExecutionEnvironment,
) : CommandLineState(environment) {

    override fun startProcess(): ProcessHandler {
        if (!SaffronCommand.trusted(configuration.project)) throw ExecutionException("Trust the project to run Saffron")
        if (!SaffronRunner.mayLaunch(configuration)) {
            throw ExecutionException("A Saffron accept, reject, prune, export or eject runs once: start it again from the Saffron tool window, which asks first.")
        }
        // Not an error: the platform says nothing about a run its user did not want after all.
        if (configuration.command == "run" && !SaffronRunner.mayRunBeside(configuration)) throw RunCanceledByUserException()
        val handler = KillableColoredProcessHandler(SaffronCommand.forConfiguration(configuration))
        SaffronRunner.launched(configuration, handler)
        ProcessTerminatedListener.attach(handler)
        return handler
    }
}
