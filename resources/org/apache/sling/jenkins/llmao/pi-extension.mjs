/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

import fs from 'node:fs';

export default function llmaoExtension(pi) {
    registerLogging(pi);
    registerUsage(pi);
}

function registerLogging(pi) {
    let quotaReported = false;

    function log(prefix, value, limit = 6000) {
        let text = String(value ?? '');
        const secret = process.env.LLMAO_PAT;
        if (secret) text = text.split(secret).join('[REDACTED]');
        text = text.replace(/\x1b\[[0-9;]*[a-zA-Z]/g, '');
        if (text.length > limit) text = `[...truncated; last ${limit} characters...]\n${text.slice(-limit)}`;
        process.stderr.write(`[${prefix}] ${text}\n`);
    }

    function textBlocks(content) {
        return (Array.isArray(content) ? content : []).filter(block => block?.type === 'text').map(block => block.text).join('\n');
    }

    pi.on('agent_start', () => { log('Pi', 'Agent started'); });
    pi.on('before_provider_request', () => { log('Pi', 'Requesting the next model response'); });

    pi.on('message_end', event => {
        const message = event.message;
        if (message?.role !== 'assistant') return;
        const output = textBlocks(message.content);
        if (output) log('Pi', `Assistant output:\n${output}`);
        log('Pi', `Model response ended: ${message.stopReason ?? 'unknown'}`);
        if (message.errorMessage) {
            if (!quotaReported && /\b429\b|rate limit exceeded/i.test(message.errorMessage)) {
                quotaReported = true;
                log('Pi', 'LLMAO quota/rate limit rejected the request. Pi retry settings and the job timeout still apply.');
            }
            log('Pi', message.errorMessage);
        }
        if (message.stopReason === 'length') log('Pi', 'Model output was truncated. Increase llmaoMaxTokens only if the gateway quota allows it.');
        // Observe only: do not change the assistant message or print reasoning.
    });

    pi.on('agent_settled', event => { log('Pi', event.aborted ? 'Agent aborted' : 'Agent settled'); });

    pi.on('tool_call', event => {
        if (event.toolName === 'bash') log('Pi tool', `bash command:\n${event.input?.command ?? ''}`, 2000);
        else log('Pi tool', `${event.toolName}: starting${event.input?.path ? ` (${event.input.path})` : ''}${event.input?.pattern ? ` pattern=${event.input.pattern}` : ''}`, 2000);
    });

    pi.on('tool_result', event => {
        log('Pi tool', `${event.toolName}: ${event.isError ? 'ERROR' : 'OK'}${event.input?.path ? ` (${event.input.path})` : ''}`);
        // Keep successful file/skill reads private, but show other tool output.
        if (event.toolName !== 'read' || event.isError) {
            const output = textBlocks(event.content);
            if (output) log('Pi tool', output);
        }
        // Return nothing: logging must not change the result seen by the model.
    });
}

function registerUsage(pi) {
    const reportFile = process.env.LLMAO_USAGE_FILE;
    const totals = { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 };
    const seenMessages = new WeakSet();
    let model = process.env.LLMAO_MODEL;
    let requests = 0;
    let responsesWithUsage = 0;
    let responsesWithoutUsage = 0;
    let requestInFlight = false;
    let reportedUsage = false;
    let settled = false;
    let aborted = false;
    let writeWarning = false;

    function checkpoint() {
        const complete = settled && !aborted && !requestInFlight && responsesWithoutUsage === 0;
        const usageStatus = responsesWithUsage === 0 ? 'unavailable' : complete ? 'complete' : 'partial';
        const report = {
            schemaVersion: 1, provider: 'llmao', model, state: settled ? 'settled' : 'running', aborted,
            usageStatus, requests, responsesWithUsage, responsesWithoutUsage,
            tokens: responsesWithUsage === 0 ? null : { ...totals }
        };
        try {
            if (!reportFile) throw new Error('No report file configured');
            // Atomically checkpoint each response, including partial runs.
            fs.writeFileSync(`${reportFile}.tmp`, `${JSON.stringify(report, null, 2)}\n`, { mode: 0o600 });
            fs.renameSync(`${reportFile}.tmp`, reportFile);
        } catch {
            if (!writeWarning) {
                process.stderr.write('[Pi usage] Could not persist the token usage report.\n');
                writeWarning = true;
            }
        }
        return report;
    }

    pi.on('session_start', (_event, ctx) => {
        model = ctx.model?.id ?? model;
        checkpoint();
    });

    pi.on('before_provider_request', () => {
        requests++;
        requestInFlight = true;
        reportedUsage = false;
        settled = false;
        checkpoint();
    });

    pi.on('provider_stream_event', event => {
        // Pi initializes usage to zero even when the gateway omitted it.
        const usage = event.data?.usage ?? event.data?.choices?.[0]?.usage;
        if (Number.isSafeInteger(usage?.prompt_tokens) && usage.prompt_tokens >= 0 &&
            Number.isSafeInteger(usage?.completion_tokens) && usage.completion_tokens >= 0) {
            reportedUsage = true;
        }
    });

    pi.on('message_end', event => {
        const message = event.message;
        if (message?.role !== 'assistant' || seenMessages.has(message)) return;
        seenMessages.add(message);
        requestInFlight = false;
        const usage = message.usage;
        const tokens = {
            input: usage?.input,
            output: usage?.output,
            cacheRead: usage?.cacheRead ?? 0,
            cacheWrite: usage?.cacheWrite ?? 0,
            total: usage?.totalTokens ?? (usage?.input + usage?.output + (usage?.cacheRead ?? 0) + (usage?.cacheWrite ?? 0))
        };
        if (reportedUsage && Object.values(tokens).every(value => Number.isSafeInteger(value) && value >= 0)) {
            responsesWithUsage++;
            for (const key of Object.keys(totals)) totals[key] += tokens[key];
        } else {
            responsesWithoutUsage++;
        }
        reportedUsage = false;
        checkpoint();
    });

    pi.on('agent_settled', event => {
        settled = true;
        aborted = Boolean(event.aborted);
        const report = checkpoint();
        process.stderr.write(`[Pi usage] ${report.tokens ? `Observed total: ${totals.total} tokens (${report.usageStatus})` : 'Token usage unavailable'}\n`);
    });
}
