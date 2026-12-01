// kt-mcpx-tasks: the io.modelcontextprotocol/tasks extension (SEP-2663) for the bridge. A tool the
// adopter marks with the SDK's ToolExecution(taskSupport) runs as a task, through core's extension SPI.

plugins {
    id("kt-mcpx-library")
}

description = "The MCP 2026-07-28 Tasks extension for kt-mcpx: SDK tools with task support run as tasks."

dependencies {
    api(project(":kt-mcpx-core"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlinx.coroutines.test)
}
