// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import com.github.ajalt.clikt.output.HelpFormatter
import com.github.ajalt.clikt.parameters.options.NullableOption
import com.github.ajalt.clikt.parameters.options.convert
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** A path as given on the command line: an empty or invalid one is a usage error. */
internal fun NullableOption<String, String>.path(): NullableOption<Path, Path> = convert { value ->
    if (value.isEmpty()) fail("empty path")
    try {
        Path.of(value)
    } catch (e: InvalidPathException) {
        fail("invalid path: ${e.reason}")
    }
}

/**
 * [params] of the help, with a short option and its value shown as "-p <port>". Clikt shows
 * "-p=<port>", which passes "=<port>" as the value.
 */
internal fun spacedShortOptions(params: List<HelpFormatter.ParameterHelp>): List<HelpFormatter.ParameterHelp> =
    params.map { param ->
        val name = (param as? HelpFormatter.ParameterHelp.Option)?.names?.singleOrNull()
        if (param is HelpFormatter.ParameterHelp.Option && param.metavar != null && name?.length == 2) {
            param.copy(names = setOf("$name ${param.metavar}"), metavar = null)
        } else {
            param
        }
    }
