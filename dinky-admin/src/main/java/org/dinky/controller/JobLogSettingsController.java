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

import org.dinky.data.result.Result;
import org.dinky.service.JobLogSettingsService;
import org.dinky.service.UserService;

import java.util.Map;

import javax.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import lombok.RequiredArgsConstructor;

/** System-wide credentials must not go through generic configuration or request-argument audit logging. */
@RestController
@SaCheckLogin
@RequiredArgsConstructor
@RequestMapping("/api/jobInstance/logFiles/settings")
public class JobLogSettingsController {
    private final JobLogSettingsService settings;
    private final UserService users;

    private boolean permitted(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (!StpUtil.isLogin() || !Boolean.TRUE.equals(users.checkSuperAdmin(StpUtil.getLoginIdAsInt()))) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        return true;
    }

    @GetMapping
    public Result<Map<String, Object>> get(HttpServletResponse response) {
        if (!permitted(response)) {
            return Result.failed("Super administrator required");
        }
        return Result.succeed(settings.get());
    }

    @PostMapping
    public Result<Map<String, Object>> save(
            @RequestBody JobLogSettingsService.Update request, HttpServletResponse response) {
        if (!permitted(response)) {
            return Result.failed("Super administrator required");
        }
        try {
            return Result.succeed(settings.save(request));
        } catch (JobLogSettingsService.InvalidSettings invalid) {
            return Result.failed(invalid.getMessage());
        } catch (IllegalStateException unavailable) {
            return Result.failed("Cannot save settings. Check the deployment key, data volume and database.");
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<Void> invalidPayload() {
        // Jackson errors may include excerpts from the supplied JSON.
        return Result.failed("Invalid settings payload");
    }
}
