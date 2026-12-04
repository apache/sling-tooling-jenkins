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

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.Strictness
import com.google.gson.ToNumberPolicy
import groovy.transform.Field
import groovy.xml.XmlSlurper

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration

import static java.nio.charset.StandardCharsets.ISO_8859_1
import static java.nio.charset.StandardCharsets.UTF_8
import static java.nio.file.LinkOption.NOFOLLOW_LINKS
import static java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE

// Pi stdout is a protocol: reject malformed JSON rather than accepting a valid prefix.
// Serialize only plain Strings/numbers/booleans: Gson would expose a GString's internals.
@Field private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT)
    .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).disableHtmlEscaping().create()
@Field private static final int PARENT_SPLIT_VERSION = 35

static Map parentCoordinates(def project) {
    String namespace = project.namespaceURI()
    require(project.name() == 'project' && namespace in ['', 'http://maven.apache.org/POM/4.0.0'],
        'Expected a Maven project document')
    def parent = project.children().find { it.name() == 'parent' && it.namespaceURI() == namespace }
    require(!parent.isEmpty(), 'pom.xml has no direct parent')
    def result = ['groupId', 'artifactId', 'version'].collectEntries { name ->
        [(name): parent.children().find { it.name() == name && it.namespaceURI() == namespace }.text().trim()]
    }
    require(result.groupId == 'org.apache.sling' && result.artifactId in ['sling', 'sling-bundle-parent'],
        'Expected an org.apache.sling:sling or sling-bundle-parent parent')
    require(result.version ==~ /[0-9]+/, 'The Sling parent must have an explicit numeric release version')
    result
}

static Map readParent(Path pom) { parentCoordinates(new XmlSlurper().parse(pom.toFile())) }

static String targetArtifact(def project, Map parent) {
    if (parent.artifactId == 'sling' && parent.version.toBigInteger() < PARENT_SPLIT_VERSION &&
        project.packaging.text().trim() == 'bundle') {
        return 'sling-bundle-parent'
    }
    parent.artifactId
}

static Map selectTarget(Map parent, String targetArtifactId, InputStream metadata) {
    def versions = new XmlSlurper().parse(metadata).versioning.versions.version
        .findAll { it.text().trim() ==~ /[0-9]+/ }
        .collect { it.text().trim().toBigInteger() }
    require(!versions.isEmpty(), 'Maven Central metadata contains no released Sling parent versions')
    def target = versions.max()
    require(target >= parent.version.toBigInteger(), "Maven Central's latest release is older than the current parent")
    boolean sameArtifact = targetArtifactId == parent.artifactId
    parent + [targetArtifactId: targetArtifactId, targetVersion: target.toString(),
        updateRequired: !sameArtifact || target.toString() != parent.version,
        mechanicalUpdate: sameArtifact && parent.version.toBigInteger() >= PARENT_SPLIT_VERSION]
}

static void checkParent(Map parent, Map expected) {
    require(parent.groupId == expected.groupId && parent.artifactId == expected.targetArtifactId,
        "Expected parent ${expected.groupId}:${expected.targetArtifactId}, found ${parent.groupId}:${parent.artifactId}")
    require(parent.version == expected.targetVersion,
        "Expected parent version ${expected.targetVersion}, found ${parent.version} (original version ${expected.version})")
    println expected.updateRequired ?
        "Parent update verified: ${parent.groupId}:${parent.artifactId} ${expected.version} -> ${parent.version}" :
        "No parent update needed: already at released version ${parent.version}"
}

static void updateParent(Path pom, Map expected) {
    require(expected.updateRequired && expected.mechanicalUpdate, 'The selected parent is not eligible for a version-only update')
    require(Files.isRegularFile(pom, NOFOLLOW_LINKS), 'The root POM must be a regular file for a mechanical update')
    String source = Files.readString(pom)
    // Locate the literal version without reserializing the POM. Mask XML comments,
    // CDATA and processing instructions while preserving source offsets.
    String markup = source.replaceAll(/(?s)<!--.*?-->|<!\[CDATA\[.*?\]\]>|<\?.*?\?>/) { ' ' * it.length() }
    def parents = markup =~ /(?s)<(?:[\w.-]+:)?parent(?:\s[^<>]*)?>(.*?)<\/(?:[\w.-]+:)?parent\s*>/
    require(parents.find(), 'Could not locate a literal parent element')
    int start = parents.start(1)
    def versions = parents.group(1) =~ /<(?:[\w.-]+:)?version(?:\s[^<>]*)?>\s*([0-9]+)\s*<\/(?:[\w.-]+:)?version\s*>/
    require(!parents.find() && versions.find() && versions.group(1) == expected.version,
        'Could not locate the original parent version unambiguously')
    String updated = source.substring(0, start + versions.start(1)) + expected.targetVersion + source.substring(start + versions.end(1))
    require(!versions.find(), 'Multiple parent versions found')
    checkParent(parentCoordinates(new XmlSlurper().parseText(updated)), expected)
    Files.writeString(pom, updated)
}

static int runPi(Path inputs) {
    def env = System.getenv()
    Closure sanitize = { value ->
        def text = value?.toString() ?: ''
        if (env.LLMAO_PAT) text = text.replace(env.LLMAO_PAT, '[REDACTED]')
        text = text.replaceAll(/\x1b\[[0-9;]*[a-zA-Z]/, '')
        text.size() > 6000 ? "[...truncated; last 6000 characters...]\n${text[-6000..-1]}" : text
    }
    Closure log = { System.err.println("[Pi] ${sanitize(it)}") }

    def command = ['pi', '--provider', 'llmao', '--model', env.LLMAO_MODEL,
        '--print', '--mode', 'json', '--tools', 'read,bash,edit,write,grep,find,ls', '--no-session',
        '--no-extensions', '--no-mcp', '--no-skills', '--no-prompt-templates',
        '--extension', inputs.resolve('pi-extension.mjs'), '--skill', "${env.HOME}/sling-whiteboard/skills",
        '--no-context-files', '--no-approve', '--system-prompt', inputs.resolve('system-prompt.txt')]
    Process pi
    try {
        pi = new ProcessBuilder(command*.toString()).redirectInput(inputs.resolve('prompt_input.txt').toFile()).start()
    } catch (IOException error) {
        log("Could not start Pi: ${error.message}")
        log('Pi did not complete a successful, settled model response.')
        return 1
    }

    // Drain both streams. Only diagnostics go to the log, never raw protocol records.
    // The Pi extension logs assistant errors; this loop only tracks the lifecycle.
    def stderr = Thread.startVirtualThread {
        pi.errorStream.withReader('UTF-8') { readLines(it) { line -> System.err.println(sanitize(line)) } }
    }
    boolean settled = false, aborted = false, protocolError = false
    def lastAssistant = null
    pi.inputStream.withReader('UTF-8') { reader ->
        readLines(reader) { line ->
            if (!line) return
            try {
                def event = JSON.fromJson(line, Object)
                if (event != null && !(event instanceof Map)) return
                switch (event.type) {
                    case 'agent_start':
                        settled = aborted = false
                        lastAssistant = null
                        break
                    case 'message_end':
                        if (event.message?.role == 'assistant') lastAssistant = event.message
                        break
                    case 'agent_settled':
                        settled = true
                        aborted = event.aborted as boolean
                        break
                }
            } catch (Exception ignored) {
                protocolError = true
                log('Invalid Pi JSON event; the run will fail.')
            }
        }
    }
    int status = pi.waitFor()
    stderr.join()
    def signal = [129: 'SIGHUP', 130: 'SIGINT', 137: 'SIGKILL', 141: 'SIGPIPE', 143: 'SIGTERM'][status]
    if (signal) log("Pi terminated by ${signal}")
    def content = lastAssistant?.content
    boolean hasToolCalls = content instanceof List && content.any { it instanceof Map && it.type == 'toolCall' }
    if (status == 0 && !protocolError && settled && !aborted && lastAssistant?.stopReason == 'stop' &&
        !lastAssistant.errorMessage && !hasToolCalls) return 0
    log('Pi did not complete a successful, settled model response.')
    status > 0 && !signal ? status : 1
}

static void readLines(Reader reader, Closure consume) {
    // Pi emits LF-delimited records, not arbitrary line separators.
    new Scanner(reader).useDelimiter('\n').withCloseable { lines ->
        while (lines.hasNext()) consume(lines.next().replaceFirst(/\r$/, ''))
    }
}

static def json(Path file) { Files.newBufferedReader(file).withCloseable { JSON.fromJson(it, Object) } }

static void require(boolean valid, String message) {
    if (!valid) throw new IllegalArgumentException(message)
}

static def inTempDirectory(String prefix, Closure task) {
    Path directory = Files.createTempDirectory(prefix)
    try {
        task(directory)
    } finally {
        directory.toFile().deleteDir()
    }
}

class Git {
    // The secret travels over Git's private credential pipe, not in an argument or file.
    static final String HELPER = '!f() { if [ "$1" = get ]; then printf "%s\\n" ' +
        '"username=x-access-token" "password=$LLMAO_GITHUB_PAT"; fi; }; f'

    Path directory
    Map<String, String> environment

    byte[] call(List args, byte[] input = null) {
        def options = ['git', '-c', 'core.hooksPath=/dev/null', '-c', 'core.fsmonitor=false',
            '-c', 'credential.helper=', '-c', 'http.followRedirects=false']
        def token = environment.LLMAO_GITHUB_PAT
        if (token) options += ['-c', "credential.helper=${HELPER}"]
        run(options + ['-C', directory] + args, input, "git ${args.first()}")
    }

    byte[] run(List command, byte[] input, String operation) {
        def builder = new ProcessBuilder(command*.toString()).directory(directory.toFile())
        builder.environment().clear()
        builder.environment().putAll(environment)
        def process = builder.start()
        def writer = Thread.startVirtualThread {
            try {
                process.outputStream.withCloseable { if (input != null) it.write(input) }
            } catch (IOException ignored) {
                // Git can close its input early; report its exit status and diagnostics below.
            }
        }
        def stdout = new ByteArrayOutputStream(), stderr = new ByteArrayOutputStream()
        process.waitForProcessOutput(stdout, stderr)
        writer.join()
        if (process.exitValue()) {
            def message = stderr.toString(UTF_8).trim()
            def token = environment.LLMAO_GITHUB_PAT
            throw new IllegalStateException("${operation} failed: ${token ? message.replace(token, '[REDACTED]') : message}")
        }
        stdout.toByteArray()
    }

    String text(Object... args) { new String(call(args.toList()), UTF_8).trim() }
}

class Publisher {
    static final String BRANCH = 'llmao/update-sling-parent-pom'
    static final String REF = "refs/heads/${BRANCH}"
    Map config
    Path workspace
    Map<String, String> environment
    Closure github
    Closure urlFor = { repository -> "https://github.com/${repository}.git" }

    static void validate(Map config) {
        ['forkRepository', 'upstreamRepository'].each { key ->
            llmao.require(config[key] ==~ /[A-Za-z0-9_-][A-Za-z0-9_.-]*\/[A-Za-z0-9_-][A-Za-z0-9_.-]*/,
                "Invalid ${key}: expected owner/repository")
        }
        llmao.require(!config.forkRepository.equalsIgnoreCase(config.upstreamRepository),
            'The fork and upstream repositories must differ')
        llmao.require(config.baseBranch ==~ /[A-Za-z0-9_-][A-Za-z0-9_.\/-]*/, 'Invalid baseBranch')
        llmao.require(config.baseBranch != BRANCH, 'The automation branch must differ from the base branch')
        ['authorName', 'authorEmail'].each { key ->
            def value = config[key]
            llmao.require(value instanceof String && value.trim() && !(value =~ /[\r\n\x00<>]/), "Invalid ${key}")
        }
    }

    private Git gitAt(Path directory) { new Git(directory: directory, environment: environment) }

    private void checkFork() {
        def fork = github("/repos/${config.forkRepository}")
        def network = [fork.parent?.full_name, fork.source?.full_name]
        llmao.require(fork.fork && network.any { config.upstreamRepository.equalsIgnoreCase(it) },
            'The configured repository is not a fork of the configured upstream')
        llmao.require(!fork.private, 'Only public forks are supported')
    }

    private String fetchBase(Git git) {
        git(['fetch', '--no-tags', urlFor(config.upstreamRepository), "refs/heads/${config.baseBranch}"])
        git.text('rev-parse', 'FETCH_HEAD')
    }

    Map prepare() {
        def git = gitAt(workspace)
        llmao.require(Files.isDirectory(workspace.resolve('.git')), 'Publishing requires a standalone Git checkout')
        llmao.require(!git.text('status', '--porcelain'), 'The project checkout must be clean before preparing publication')
        llmao.require(!paths(git(['ls-files', '-t', '-z'])).any { it.startsWith('S ') },
            'Publishing does not support sparse or skip-worktree checkouts')
        git(['check-ref-format', "refs/heads/${config.baseBranch}"])
        checkFork()
        def base = fetchBase(git)
        git(['checkout', '--detach', base])
        def tip = git.text('ls-remote', '--heads', urlFor(config.forkRepository), REF)
        [baseCommit: base, forkBranchTip: tip ? tip.tokenize().first() : '']
    }

    private Map openPr() {
        def query = [state: 'open', head: "${config.forkRepository.split('/')[0]}:${BRANCH}",
            base: config.baseBranch, per_page: '100'].collect { key, value ->
            "${key}=${URLEncoder.encode(value.toString(), UTF_8)}"
        }.join('&')
        def matches = github("/repos/${config.upstreamRepository}/pulls?${query}").findAll { pr ->
            config.forkRepository.equalsIgnoreCase(pr.head?.repo?.full_name) && pr.head.ref == BRANCH &&
                config.upstreamRepository.equalsIgnoreCase(pr.base?.repo?.full_name) && pr.base.ref == config.baseBranch
        }
        llmao.require(matches.size() <= 1, 'Multiple matching open PRs exist; refusing to choose one')
        matches ? matches.first() : null
    }

    private static List<String> paths(byte[] bytes) {
        // Use Latin-1 as a reversible byte mapping, including non-UTF-8 Git paths.
        new String(bytes, ISO_8859_1).split('\u0000').findAll { it }
    }

    private Path workspacePath(String path) {
        def segments = path.split('/') as List
        llmao.require(!path.startsWith('/') && !segments.any { it in ['..', '.git'] }, 'Unsafe path in publication snapshot')
        // A file URI lets the Unix filesystem provider decode the original path bytes.
        def encoded = segments.collect { segment -> segment.getBytes(ISO_8859_1).collect { String.format('%%%02x', it) }.join() }.join('/')
        // URI.resolve drops the triple slash that selects byte-preserving decoding on Unix.
        Path.of(URI.create(workspace.toUri().toASCIIString() + encoded))
    }

    String snapshotTree(Git git) {
        // Fresh index and raw bytes: no project Git hooks, attributes/filters or signing with the PAT.
        def files = paths(git(["--work-tree=${workspace}", 'ls-files', '--cached', '--others', '--exclude-standard', '-z'])).toSorted().unique()
        def entries = new ByteArrayOutputStream()
        for (String file : files) {
            def path = workspacePath(file)
            for (def parent = path.parent; parent != workspace; parent = parent.parent) {
                llmao.require(!Files.isSymbolicLink(parent), 'Refusing to traverse a symlink directory in the snapshot')
            }
            BasicFileAttributes attributes
            try {
                attributes = Files.readAttributes(path, BasicFileAttributes, NOFOLLOW_LINKS)
            } catch (java.nio.file.NoSuchFileException ignored) {
                entries.write("0 ${'0' * 40}\t${file}\u0000".getBytes(ISO_8859_1))
                continue
            }
            String mode
            byte[] content
            if (attributes.isSymbolicLink()) {
                mode = '120000'
                // Pass the path via stdin and capture readlink's raw target, without a trailing newline.
                def target = git.run(['bash', '-c', 'IFS= read -r -d "" path && exec readlink -z -- "$1/$path"',
                    'readlink', workspace], "${file}\u0000".getBytes(ISO_8859_1), 'readlink')
                content = Arrays.copyOf(target, target.length - 1)
            } else {
                llmao.require(attributes.isRegularFile(), 'Only regular files and symlinks can be published (no submodules)')
                mode = Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).contains(OWNER_EXECUTE) ? '100755' : '100644'
                content = Files.readAllBytes(path)
            }
            def blob = new String(git(['hash-object', '-w', '--stdin'], content), UTF_8).trim()
            entries.write("${mode} ${blob}\t${file}\u0000".getBytes(ISO_8859_1))
        }
        git(['update-index', '-z', '--index-info'], entries.toByteArray())
        git.text('write-tree')
    }

    Map publish(Map plan, Map expected, Map piAttempt) {
        ['baseCommit', 'forkBranchTip'].each { key ->
            def value = plan[key]
            llmao.require(value ==~ /[0-9a-f]{40}/ || (key == 'forkBranchTip' && value == ''), "Invalid publication plan ${key}")
        }
        llmao.require(gitAt(workspace).text('rev-parse', 'HEAD') == plan.baseCommit,
            'The checkout base changed after publication preparation')
        llmao.inTempDirectory('llmao-publish-') { directory ->
            def git = gitAt(directory)
            git(['init', '--quiet'])
            llmao.require(fetchBase(git) == plan.baseCommit, 'Upstream advanced after verification; rerun against the new base')
            git(['read-tree', plan.baseCommit])
            def tree = snapshotTree(git)
            boolean piFailed = piAttempt?.result == 'FAILURE'
            String body = prBody(expected, piAttempt)
            if (tree == git.text('rev-parse', "${plan.baseCommit}^{tree}")) {
                if (!piFailed) return [status: 'skipped', reason: 'no-changes', branch: BRANCH]
                // GitHub needs a diff. Leave the project untouched and put the
                // failed no-change attempt's report in the publishing tree only.
                body += '\n\nPi left no publishable project changes.'
                String path = 'llmao-parent-upgrade-failure.md'
                for (int suffix = 2; git.text('ls-files', '--', path); suffix++) {
                    path = "llmao-parent-upgrade-failure-${suffix}.md"
                }
                def blob = new String(git(['hash-object', '-w', '--stdin'], (body + '\n').getBytes(UTF_8)), UTF_8).trim()
                git(['update-index', '--add', '--cacheinfo', "100644,${blob},${path}"])
                tree = git.text('write-tree')
            }
            checkFork()
            def pr = openPr()
            String title = "${piFailed ? 'Attempt to update' : 'Update'} Sling parent to ${expected.targetVersion}"
            def commit = git.text('commit-tree', tree, '-p', plan.baseCommit, '-m', title)
            git(['update-ref', REF, commit])
            // An empty lease requires the branch not to exist; always use the recorded tip.
            git(['push', '--porcelain', "--force-with-lease=${REF}:${plan.forkBranchTip}",
                urlFor(config.forkRepository), "${REF}:${REF}"])
            updatePr(pr, title, body) + [branch: BRANCH, commit: commit]
        }
    }

    private String prBody(Map expected, Map piAttempt) {
        String body = "Parent upgrade from `${expected.groupId}:${expected.artifactId}:${expected.version}` " +
            "to `${expected.groupId}:${expected.targetArtifactId}:${expected.targetVersion}`.\n\n"
        if (piAttempt?.result == 'FAILURE') {
            body += "**Pi upgrade failed:** ${piAttempt.step} (exit code ${piAttempt.exitCode}). " +
                'The result requires manual follow-up.'
        } else {
            body += piAttempt ? '**Pi upgrade succeeded.** ' : 'Mechanically updated the parent version without Pi. '
            body += 'Jenkins verified the parent coordinates/version and ran `mvn -B -ntp clean verify` with Java 21.'
        }
        if (config.buildUrl ==~ /https?:\/\/[^\s<>]+/) body += "\n\nJenkins build: ${config.buildUrl}"
        body
    }

    private Map updatePr(Map pr, String title, String body) {
        def status = pr ? 'reused' : 'created'
        def pulls = "/repos/${config.upstreamRepository}/pulls"
        def data = [title: title, body: body]
        if (pr != null) {
            pr = github("${pulls}/${pr.number as long}", data, 'PATCH')
        } else {
            data += [head: "${config.forkRepository.split('/')[0]}:${BRANCH}".toString(), base: config.baseBranch, draft: true]
            try {
                pr = github(pulls, data, 'POST')
            } catch (IOException error) {
                // A failed response can follow a successful POST; don't create another PR.
                pr = openPr()
                if (pr == null) throw error
                status = 'reused'
            }
        }
        llmao.require(pr.state == 'open', 'The PR closed during publication; rerun to find or create an open PR')
        llmao.require(pr.html_url ==~ /(?i)https:\/\/github\.com\/${java.util.regex.Pattern.quote(config.upstreamRepository)}\/pull\/[0-9]+/,
            'GitHub returned an unexpected PR URL')
        [status: status, url: pr.html_url, number: pr.number]
    }
}

static Map gitEnvironment(Map config, Path home, String token) {
    def env = System.getenv().findAll { key, value ->
        !key.startsWith('GIT_') && !(key in ['LLMAO_PAT', 'LLMAO_GITHUB_PAT'])
    }
    env += [HOME: home.toString(), XDG_CONFIG_HOME: home.toString(), GIT_CONFIG_NOSYSTEM: '1', GIT_TERMINAL_PROMPT: '0',
        GIT_AUTHOR_NAME: config.authorName, GIT_AUTHOR_EMAIL: config.authorEmail,
        GIT_COMMITTER_NAME: config.authorName, GIT_COMMITTER_EMAIL: config.authorEmail]
    if (token) env.LLMAO_GITHUB_PAT = token
    env
}

static Closure githubApi(String token) {
    // The default redirect policy is NEVER: don't forward Authorization on a redirect.
    def client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(60)).build()
    return { String path, Map data = null, String method = 'GET' ->
        def request = HttpRequest.newBuilder(URI.create("https://api.github.com${path}"))
            .timeout(Duration.ofSeconds(60))
            .header('Accept', 'application/vnd.github+json').header('User-Agent', 'sling-llmao-jenkins')
            .header('X-GitHub-Api-Version', '2022-11-28')
        if (token) request.header('Authorization', "Bearer ${token}")
        if (data != null) {
            request.header('Content-Type', 'application/json')
                .method(method, HttpRequest.BodyPublishers.ofString(JSON.toJson(data)))
        }
        def response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        // Response bodies and headers can contain sensitive diagnostics.
        if (!(response.statusCode() in 200..299)) throw new IOException("GitHub API returned HTTP ${response.statusCode()}")
        JSON.fromJson(response.body(), Object)
    }
}

def action = args[0]
def workspace = Path.of('/workspace'), inputs = Path.of('/inputs')
boolean publishing = action in ['prepare-publication', 'publish']
def token = action == 'publish' ? System.getenv('LLMAO_GITHUB_PAT') : ''
try {
    switch (action) {
        case 'prepare-parent':
            def project = new XmlSlurper().parse(workspace.resolve('pom.xml').toFile())
            def parent = parentCoordinates(project)
            String artifact = targetArtifact(project, parent)
            def metadata = URI.create("https://repo.maven.apache.org/maven2/org/apache/sling/${artifact}/maven-metadata.xml")
                .toURL().openConnection()
            metadata.connectTimeout = metadata.readTimeout = 60_000
            println metadata.inputStream.withCloseable { JSON.toJson(selectTarget(parent, artifact, it)) }
            break
        case 'update-parent':
            updateParent(workspace.resolve('pom.xml'), json(inputs.resolve('expected-parent.json')))
            break
        case 'check-parent':
            checkParent(readParent(workspace.resolve('pom.xml')), json(inputs.resolve('expected-parent.json')))
            break
        case 'pi':
            System.exit(runPi(inputs))
            break
        case 'prepare-publication':
        case 'publish':
            require(action != 'publish' || !!token, 'The GitHub publishing credential is missing')
            def config = json(inputs.resolve('publish-config.json'))
            Publisher.validate(config)
            def result = inTempDirectory('llmao-git-home-') { home ->
                def publisher = new Publisher(config: config, workspace: workspace, github: githubApi(token),
                    environment: gitEnvironment(config, home, token))
                action == 'prepare-publication' ? publisher.prepare() :
                    publisher.publish(json(inputs.resolve('publication-plan.json')), json(inputs.resolve('expected-parent.json')),
                        json(inputs.resolve('update-result.json')).piAttempt)
            }
            println JSON.toJson(result)
            break
        default:
            throw new IllegalArgumentException("Unknown LLMAO action: ${action}")
    }
} catch (Exception error) {
    def message = error.message ?: error.class.simpleName
    if (token) message = message.replace(token, '[REDACTED]')
    System.err.println("${publishing ? 'Pull request publishing' : 'Parent POM check'} failed: ${message}")
    System.exit(1)
}
