/*
 *
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package org.dinky.controller;

import org.dinky.data.constant.BaseConstant;
import org.dinky.data.model.job.JobLogPod;
import org.dinky.data.result.Result;
import org.dinky.service.JobInstanceService;
import org.dinky.service.JobLogExecutionService;
import org.dinky.service.JobLogService;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.List;

import javax.servlet.http.HttpServletResponse;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import lombok.RequiredArgsConstructor;
import lombok.Data;

@RestController
@SaCheckLogin
// The built-in administrator receives *:*:*, which does not match a two-part menu name.
@SaCheckPermission(value = {"devops:joblist", BaseConstant.ALL_PERMISSION}, mode = SaMode.OR, orRole = "SuperAdmin")
@RequiredArgsConstructor
@RequestMapping("/api/jobInstance/logFiles")
public class JobLogController {
    private final JobLogService service;
    private final JobInstanceService instances;
    private final JobLogExecutionService executions;
    private static final Pattern RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");
    private static final long ZIP_LIMIT = 500L * 1024 * 1024;

    @GetMapping("/{id}/preview")
    public Result<Map<String, Object>> preview(
            @PathVariable Integer id, @RequestParam String fileName,
            @RequestParam(required = false) String fileId,
            @RequestParam(defaultValue = "-1") long offset,
            @RequestParam(defaultValue = "65536") int limit, HttpServletResponse response) throws IOException {
        if (limit < 1 || limit > 262144 || offset < -1 || offset > Long.MAX_VALUE - limit) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        HttpURLConnection file = service.open(id, fileName, offset, limit, fileId);
        try (InputStream in = file.getInputStream()) {
            long size = file.getContentLengthLong();
            long start = 0;
            if (file.getResponseCode() == 206) {
                Matcher range = RANGE.matcher(String.valueOf(file.getHeaderField("Content-Range")));
                if (!range.matches()) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                start = Long.parseLong(range.group(1));
                size = Long.parseLong(range.group(3));
            } else if (size > limit || offset > 0) {
                throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "Upgrade the log Agent for ranges");
            }
            byte[] bytes = new byte[limit];
            int used = 0;
            while (used < limit) {
                int n = in.read(bytes, used, limit - used);
                if (n < 0) break;
                used += n;
            }
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("offset", start);
            page.put("end", start + used);
            page.put("size", size);
            page.put("text", new String(bytes, 0, used, StandardCharsets.UTF_8));
            return Result.succeed(page);
        } finally {
            file.disconnect();
        }
    }

    @Data
    public static class Selection {
        private Integer id;
        private String fileName;
        private String fileId;
    }

    @PostMapping("/batch")
    public void batch(@RequestBody List<Selection> items, HttpServletResponse response) throws IOException {
        if (items == null || items.isEmpty() || items.size() > 20) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        List<HttpURLConnection> files = new ArrayList<>();
        Integer instance = null;
        long remaining = ZIP_LIMIT;
        try {
            for (Selection item : items) {
                if (item == null || item.id == null || item.fileName == null || item.fileName.contains(":")) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                }
                Integer owner = service.authorizedPod(item.id).getJobInstanceId();
                if (instance != null && !instance.equals(owner)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                instance = owner;
                HttpURLConnection file = service.open(item.id, item.fileName, 0, 0, item.fileId);
                files.add(file);
                long size = file.getContentLengthLong();
                if (size < 0 || size > remaining) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
                remaining -= size;
            }
            response.setContentType("application/zip");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=job-" + instance + "-logs.zip");
            try (ZipOutputStream zip = new ZipOutputStream(response.getOutputStream())) {
                byte[] buffer = new byte[65536];
                for (int i = 0; i < items.size(); i++) {
                    Selection item = items.get(i);
                    HttpURLConnection file = files.get(i);
                    zip.putNextEntry(new ZipEntry((i + 1) + "-pod-" + item.id + "/" + item.fileName));
                    long pending = file.getContentLengthLong();
                    try (InputStream in = file.getInputStream()) {
                        while (pending > 0) {
                            int count = in.read(buffer, 0, (int) Math.min(buffer.length, pending));
                            if (count < 0) throw new IOException("Log truncated during download");
                            zip.write(buffer, 0, count);
                            pending -= count;
                        }
                    }
                    zip.closeEntry();
                }
            }
        } finally {
            files.forEach(HttpURLConnection::disconnect);
        }
    }

    @GetMapping("/execution")
    public Result<JobLogExecutionService.Observation> execution(@RequestParam Integer jobInstanceId) {
        return Result.succeed(
                executions.observe(instances.getJobInfoDetailInfo(service.authorizedInstance(jobInstanceId))));
    }

    @GetMapping
    public Result<List<JobLogPod>> list(@RequestParam Integer jobInstanceId) {
        return Result.succeed(service.list(jobInstanceId, instances::getJobInfoDetailInfo));
    }

    @GetMapping("/{id}/download")
    public void download(@PathVariable Integer id, @RequestParam String fileName,
            @RequestParam(required = false) String fileId, HttpServletResponse response)
            throws IOException {
        HttpURLConnection connection = service.open(id, fileName, 0, 0, fileId);
        try (InputStream input = connection.getInputStream()) {
            response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader(
                    HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.attachment()
                            .filename(fileName, StandardCharsets.UTF_8)
                            .build()
                            .toString());
            long length = connection.getContentLengthLong();
            if (length >= 0) {
                response.setContentLengthLong(length);
            }
            StreamUtils.copy(input, response.getOutputStream());
        } finally {
            connection.disconnect();
        }
    }
}
