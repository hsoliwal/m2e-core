/*******************************************************************************
 * Copyright (c) 2026 Aman Poonia and others
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *      Aman Poonia - initial API and implementation
 *******************************************************************************/
package org.eclipse.m2e.jdt.tests;

import static org.eclipse.m2e.tests.common.MavenProjectHelpers.importProject;
import static org.eclipse.m2e.tests.common.MavenProjectHelpers.waitForJobsToComplete;
import static org.eclipse.m2e.tests.common.WorkspaceHelpers.findErrorMarkers;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.jdt.core.IClasspathAttribute;
import org.eclipse.jdt.core.IClasspathContainer;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.m2e.jdt.IClasspathManager;
import org.eclipse.m2e.jdt.internal.BuildPathManager;
import org.eclipse.m2e.tests.common.MavenProjectTest;
import org.junit.jupiter.api.Test;

@SuppressWarnings("restriction")
@MavenProjectTest
public class TestJarWorkspaceResolutionTest {

  @Test
  public void testJarWorkspaceDependencyResolution() throws Exception {
    // module-a: produces test-jar; module-b: depends on module-a:test-jar in compile scope
    IProject moduleA = importProject("projects/testJarWorkspace/module-a/pom.xml");
    IProject moduleB = importProject("projects/testJarWorkspace/module-b/pom.xml");
    waitForJobsToComplete();

    moduleA.build(IncrementalProjectBuilder.FULL_BUILD, null);
    moduleB.build(IncrementalProjectBuilder.FULL_BUILD, null);
    waitForJobsToComplete();

    assertEquals(List.of(), findErrorMarkers(moduleA), "Module-A should have no errors");
    assertEquals(List.of(), findErrorMarkers(moduleB), "Module-B should have no compilation errors");

    // The workspace dependency on module-a's test-jar is in the Maven container
    IClasspathContainer containerB = BuildPathManager.getMaven2ClasspathContainer(JavaCore.create(moduleB));
    assertNotNull(containerB, "Maven container must exist for module-b");
    IClasspathEntry[] containerEntries = containerB.getClasspathEntries();

    // Should have a project entry for module-a
    Optional<IClasspathEntry> projectEntry = Arrays.stream(containerEntries)
        .filter(e -> e.getEntryKind() == IClasspathEntry.CPE_PROJECT
            && e.getPath().segment(0).equals("module-a"))
        .findFirst();
    assertTrue(projectEntry.isPresent(), "Module-B should have project dependency on module-a");

    // The project entry must NOT have WITHOUT_TEST_CODE set — that's how test sources are exposed
    IClasspathAttribute withoutTestCode = getClasspathAttribute(projectEntry.get(),
        IClasspathManager.WITHOUT_TEST_CODE);
    assertNull(withoutTestCode, "WITHOUT_TEST_CODE must not be set on test-jar project entry");
  }

  @Test
  public void testJarWithClassifierWorkspaceDependencyResolution() throws Exception {
    // <classifier>tests</classifier> instead of <type>test-jar</type>
    IProject moduleA = importProject("projects/testJarWorkspace/module-a/pom.xml");
    IProject moduleC = importProject("projects/testJarWorkspace/module-c/pom.xml");
    waitForJobsToComplete();

    moduleA.build(IncrementalProjectBuilder.FULL_BUILD, null);
    moduleC.build(IncrementalProjectBuilder.FULL_BUILD, null);
    waitForJobsToComplete();

    assertEquals(List.of(), findErrorMarkers(moduleA), "Module-A should have no errors");
    assertEquals(List.of(),
        findErrorMarkers(moduleC), "Module-C should have no compilation errors (classifier=tests)");

    IClasspathContainer containerC = BuildPathManager.getMaven2ClasspathContainer(JavaCore.create(moduleC));
    assertNotNull(containerC, "Maven container must exist for module-c");
    Optional<IClasspathEntry> projectEntry = Arrays.stream(containerC.getClasspathEntries())
        .filter(e -> e.getEntryKind() == IClasspathEntry.CPE_PROJECT
            && e.getPath().segment(0).equals("module-a"))
        .findFirst();
    assertTrue(projectEntry.isPresent(), "Module-C should have project dependency on module-a (classifier=tests)");
    assertNull(getClasspathAttribute(projectEntry.get(), IClasspathManager.WITHOUT_TEST_CODE),
        "WITHOUT_TEST_CODE must not be set on classifier=tests project entry");
  }

  @Test
  public void testRegularDependencyDoesNotGetTestClasses() throws Exception {
    // Regular (non-test-jar) dependency: WITHOUT_TEST_CODE must be set, test sources hidden
    IProject moduleA = importProject("projects/testJarWorkspace/module-a/pom.xml");
    IProject moduleD = importProject("projects/testJarWorkspace/module-d/pom.xml");
    waitForJobsToComplete();

    moduleA.build(IncrementalProjectBuilder.FULL_BUILD, null);
    moduleD.build(IncrementalProjectBuilder.FULL_BUILD, null);
    waitForJobsToComplete();

    IClasspathContainer containerD = BuildPathManager.getMaven2ClasspathContainer(JavaCore.create(moduleD));
    assertNotNull(containerD, "Maven container must exist for module-d");
    IClasspathEntry[] containerEntries = containerD.getClasspathEntries();

    Optional<IClasspathEntry> projectEntry = Arrays.stream(containerEntries)
        .filter(e -> e.getEntryKind() == IClasspathEntry.CPE_PROJECT
            && e.getPath().segment(0).equals("module-a"))
        .findFirst();
    assertTrue(projectEntry.isPresent(), "Module-D should have project dependency on module-a");

    // Regular dependency must have WITHOUT_TEST_CODE=true so test sources stay hidden
    IClasspathAttribute withoutTestCode = getClasspathAttribute(projectEntry.get(),
        IClasspathManager.WITHOUT_TEST_CODE);
    assertTrue(withoutTestCode != null && "true".equals(withoutTestCode.getValue()),
        "WITHOUT_TEST_CODE must be set for regular dependency");

    // Should also have no library entries for test-classes in the container
    boolean hasTestClassesEntry = Arrays.stream(containerEntries)
        .anyMatch(e -> e.getEntryKind() == IClasspathEntry.CPE_LIBRARY
            && e.getPath().toString().contains("module-a")
            && e.getPath().toString().endsWith("test-classes"));
    assertFalse(hasTestClassesEntry, "Module-D should NOT have test-classes library entry");

    assertEquals(List.of(), findErrorMarkers(moduleD), "Module-D should have no errors");
  }

  @Test
  public void testTestJarInTestScope() throws Exception {
    // test-jar dependency in test scope: project entry should have test attribute
    IProject moduleA = importProject("projects/testJarWorkspace/module-a/pom.xml");
    IProject moduleE = importProject("projects/testJarWorkspace/module-e/pom.xml");
    waitForJobsToComplete();

    moduleA.build(IncrementalProjectBuilder.FULL_BUILD, null);
    moduleE.build(IncrementalProjectBuilder.FULL_BUILD, null);
    waitForJobsToComplete();

    assertEquals(List.of(), findErrorMarkers(moduleA), "Module-A should have no errors");
    assertEquals(List.of(),
        findErrorMarkers(moduleE), "Module-E should have no errors (test-jar in test scope)");

    IClasspathContainer containerE = BuildPathManager.getMaven2ClasspathContainer(JavaCore.create(moduleE));
    assertNotNull(containerE, "Maven container must exist for module-e");
    IClasspathEntry[] containerEntries = containerE.getClasspathEntries();

    Optional<IClasspathEntry> projectEntry = Arrays.stream(containerEntries)
        .filter(e -> e.getEntryKind() == IClasspathEntry.CPE_PROJECT
            && e.getPath().segment(0).equals("module-a"))
        .findFirst();
    assertTrue(projectEntry.isPresent(), "Module-E should have project dependency on module-a");

    // Project entry should be test-only (test scope)
    IClasspathAttribute testAttr = getClasspathAttribute(projectEntry.get(), IClasspathManager.TEST_ATTRIBUTE);
    assertTrue(testAttr != null && "true".equals(testAttr.getValue()),
        "Test-scope test-jar entry should have test=true attribute");

    // WITHOUT_TEST_CODE must NOT be set so test sources are accessible
    IClasspathAttribute withoutTestCode = getClasspathAttribute(projectEntry.get(),
        IClasspathManager.WITHOUT_TEST_CODE);
    assertNull(withoutTestCode, "WITHOUT_TEST_CODE must not be set on test-jar project entry");
  }

  @Test
  public void testTestJarProducerTestDepsNotFlaggedAsTest() throws Exception {
    // A project that auto-produces a test-jar should also have its own test-scope deps
    // NOT marked test=true (so test code can compile against them), same as with the explicit flag.
    IProject moduleA = importProject("projects/testJarWorkspace/module-a/pom.xml");
    waitForJobsToComplete();
    moduleA.build(IncrementalProjectBuilder.FULL_BUILD, null);
    waitForJobsToComplete();

    IClasspathContainer containerA = BuildPathManager.getMaven2ClasspathContainer(JavaCore.create(moduleA));
    assertNotNull(containerA, "Maven container must exist for module-a");

    // junit is a test-scope dep of module-a; because module-a produces a test-jar,
    // hasTestFlagDisabled returns true and junit must NOT have test=true
    Optional<IClasspathEntry> junitEntry = Arrays.stream(containerA.getClasspathEntries())
        .filter(e -> e.getEntryKind() == IClasspathEntry.CPE_LIBRARY
            && e.getPath().lastSegment().startsWith("junit"))
        .findFirst();
    assertTrue(junitEntry.isPresent(), "Module-A should have junit on classpath");
    IClasspathAttribute testAttr = getClasspathAttribute(junitEntry.get(), IClasspathManager.TEST_ATTRIBUTE);
    assertNull(testAttr, "Test-scope dep of a test-jar producer must NOT have test=true (auto-detection)");
  }

  private static IClasspathAttribute getClasspathAttribute(IClasspathEntry entry, String name) {
    for(IClasspathAttribute attr : entry.getExtraAttributes()) {
      if(name.equals(attr.getName())) {
        return attr;
      }
    }
    return null;
  }
}
