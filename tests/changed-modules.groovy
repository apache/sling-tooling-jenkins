/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

// Run from the repository root with: groovy tests/changed-modules.groovy
class Build {
    String result = 'SUCCESS'
    String displayName
    String getCurrentResult() { result }
}

def loader = new GroovyClassLoader(getClass().classLoader)
loader.parseClass('''
    package org.apache.sling.jenkins
    class SlingJenkinsHelper {
        def runWithErrorHandling(config, Closure build) {
            try {
                build()
            } catch (Exception e) {
                build.owner.currentBuild.result = e instanceof InterruptedException ? 'ABORTED' : 'FAILURE'
                throw e
            }
        }
    }
''')

// Jenkins' Groovy accepts the two pre-existing local static constants; stock Groovy does not.
def source = new File('vars/slingOsgiBundleBuild.groovy').text.replace('static final String', 'final String')
def start = { Map scenario = [:] ->
    def poms = scenario.poms ?: [
        'pom.xml': ['slingshot', 'mail-archive'],
        'slingshot/pom.xml': [],
        'mail-archive/pom.xml': ['server', 'ui'],
        'mail-archive/server/pom.xml': [],
        'mail-archive/ui/pom.xml': []
    ]
    def commands = [:].withDefault { [] }
    def checks = []
    def log = []
    def build = new Build()
    def stageName
    def nodeLabel
    def runMaven = { command, launcher ->
        if ( command.startsWith('mvn ') ) {
            commands[launcher].add(command.toString())
            if ( scenario.failStage == stageName ) {
                throw scenario.failure
            }
        }
    }
    def config = [jdks: [17], mavenGoal: 'verify'] + (scenario.config ?: [:])
    def bindings = new Binding([
        env: [BRANCH_NAME: 'PR-1', CHANGE_ID: '1', CHANGE_TARGET: 'master', BUILD_NUMBER: '7'] + (scenario.env ?: [:]),
        BRANCH_NAME: scenario.env?.BRANCH_NAME ?: 'PR-1', CHANGE_BRANCH: 'example', CHANGE_ID: '1', CHANGE_TARGET: 'master',
        currentBuild: build,
        scm: 'scm',
        checkout: { scm -> },
        node: { label, Closure body -> nodeLabel = label; body() },
        stage: { name, Closure body -> stageName = name; body() },
        timeout: { Map options, Closure body -> body() },
        dir: { name, Closure body -> body() },
        withMaven: { Map options, Closure body -> body() },
        withCredentials: { List options, Closure body -> body() },
        parallel: { Map branches -> branches.findAll { it.key != 'failFast' }.values()*.call() },
        sh: { command ->
            if ( command instanceof Map ) {
                if ( command.script.startsWith('git config') ) {
                    return 'https://github.com/apache/sling-samples.git\n'
                }
                assert command.script.contains('git diff --merge-base --name-only -z --no-renames FETCH_HEAD HEAD --')
                if ( scenario.gitFailure ) {
                    throw scenario.gitFailure
                }
                return scenario.get('diff', 'slingshot/src/main/Example.java\u0000')
            }
            runMaven(command, 'sh')
        },
        bat: { command -> runMaven(command, 'bat') },
        isUnix: { nodeLabel != 'Windows' },
        fileExists: { path -> path == '.sling-module.json' || path in (scenario.files ?: []) },
        readJSON: { Map args -> [jenkins: config] },
        readMavenPom: { Map args = [:] ->
            if (!args.file) return [version: '1.0']
            assert poms.containsKey(args.file.toString())
            [modules: poms[args.file.toString()], profiles: args.file == 'pom.xml' ? scenario.profiles ?: [] : []]
        },
        publishChecks: { Map args ->
            if (scenario.noChecks) throw new NoSuchMethodError('publishChecks')
            checks.add(args)
        },
        echo: { message -> log.add(message.toString()) }
    ])
    ['properties', 'pipelineTriggers', 'buildDiscarder', 'logRotator', 'cron', 'artifactsPublisher',
     'junitPublisher', 'openTasksPublisher', 'dependenciesFingerprintPublisher', 'string'].each { name ->
        bindings.setVariable(name, { arg -> arg })
    }
    def pipeline = new GroovyShell(loader, bindings).parse(source)
    Throwable thrown = null
    try {
        pipeline.call()
    } catch (Exception e) {
        thrown = e
    }
    [commands: commands.values().flatten(), windowsCommands: commands.bat, checks: checks,
     build: build, log: log, thrown: thrown]
}

def enabled = [config: [buildChangedModules: true]]
def partial = start(enabled)
assert !partial.thrown
assert partial.commands.size() == 3 // Sanity check and two matrix legs, no SonarCloud.
assert partial.windowsCommands.size() == 1
assert partial.commands.every { it.endsWith(' -pl slingshot -am') }
assert partial.build.displayName == '#7 (module slingshot)'
assert partial.checks*.name == ['module slingshot']
assert partial.checks*.conclusion == ['SUCCESS']

def nested = start(enabled + [diff: 'slingshot/pom.xml\u0000mail-archive/ui/src/example\nname\u0000mail-archive/ui/README.md\u0000'])
assert !nested.thrown
assert nested.commands.every { it.endsWith(' -pl mail-archive/ui,slingshot -am') }
assert nested.checks*.name == ['modules mail-archive/ui, slingshot']

def fullBuilds = [[:], enabled + [env: [BRANCH_NAME: 'master', CHANGE_ID: null, CHANGE_TARGET: null]],
    enabled + [env: [BRANCH_NAME: 'feature', CHANGE_ID: null, CHANGE_TARGET: null]],
    enabled + [gitFailure: new IOException('Missing base')], enabled + [files: ['.mvn/maven.config']],
    [config: [buildChangedModules: true, additionalMavenParams: '--projects=slingshot']],
    enabled + [profiles: [[modules: ['jdk-specific']]]]]
['', 'slingshot/src/Example.java\u0000pom.xml\u0000', 'mail-archive/pom.xml\u0000',
 'slingshot/src/Example.java\u0000DEPRECATED/other/pom.xml\u0000'].each { diff ->
    fullBuilds.add(enabled + [diff: diff])
}
fullBuilds.each { scenario ->
    def full = start(scenario)
    assert !full.thrown
    assert full.commands.every { !it.contains(' -am') }
    assert full.commands.any { it.contains(':sonar ') }
    assert !full.checks
    assert !full.build.displayName
}

[(new IOException('Build failed')): 'FAILURE', (new InterruptedException('Interrupted')): 'CANCELED'].each { error, result ->
    def failed = start(enabled + [failStage: 'Sanity Check', failure: error])
    assert failed.thrown.is(error)
    assert failed.checks*.conclusion == [result]
}

def withoutChecks = start(enabled + [noChecks: true])
assert !withoutChecks.thrown
assert withoutChecks.build.displayName == '#7 (module slingshot)'
assert withoutChecks.log.any { it.contains('Checks API step is unavailable') }
println 'Changed-module pipeline tests passed.'
