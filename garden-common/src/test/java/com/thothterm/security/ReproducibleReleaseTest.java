/*
 * Copyright (C) 2026 ThothTerm.  All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.thothterm.security;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Pattern;

/**
 * F-Droid publishes our signed APK only if its own build of the tag matches it
 * entry for entry. AGP's version-control-info.textproto holds the commit when
 * git is readable and an error when it is not (a git worktree, a source
 * tarball), so arch 0.1.5, security 0.1.4 and ubuntu 0.3.5, built in a
 * worktree, failed F-Droid's comparison. Every app's release build leaves it out.
 */
public class ReproducibleReleaseTest {
    private static final File ROOT = new File("..");
    private static final Pattern VCS_INFO_OFF =
            Pattern.compile("\\n        release \\{\\n(?:(?!\\n        \\}).)*?vcsInfo \\{\\s*include = false\\s*\\}",
                    Pattern.DOTALL);

    @Test
    public void everyStoreAppReleaseBuildOmitsVcsInfo() throws IOException {
        File[] modules = ROOT.listFiles((dir, name) -> name.equals("term-ubuntu")
                || (name.startsWith("garden-") && !name.equals("garden-common")));
        assertTrue(modules != null && modules.length >= 4);
        for (File module : modules) {
            File gradle = new File(module, "build.gradle");
            String text = new String(Files.readAllBytes(gradle.toPath()), StandardCharsets.UTF_8);
            assertTrue(gradle + ": release build type must set vcsInfo { include = false }",
                    VCS_INFO_OFF.matcher(text).find());
        }
    }
}
