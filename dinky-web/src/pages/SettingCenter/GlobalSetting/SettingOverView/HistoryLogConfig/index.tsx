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

import { API_CONSTANTS } from '@/services/endpoints';
import { RESPONSE_CODE, SWITCH_OPTIONS } from '@/services/constants';
import { l } from '@/utils/intl';
import { handleCopyToClipboard } from '@/utils/function';
import { CopyOutlined, ReloadOutlined, SaveOutlined } from '@ant-design/icons';
import {
  Alert, Button, Col, Form, Input, InputNumber, Radio, Row, Space, Spin, Switch,
  Tag, Typography, message, theme
} from 'antd';
import { useEffect, useRef, useState } from 'react';

type Options = {
  enabled: boolean;
  mode: 'AGENT' | 'NFS';
  agentPort: number;
  agentScheme: 'http' | 'https';
  agentRoot: string;
  nfsClaim: string;
  nfsSubdir: string;
  directoryTemplate: string;
  connectTimeoutMs: number;
  readTimeoutMs: number;
};
type Status = {
  tokenConfigured: boolean;
  tokenSource: 'DATABASE' | 'ENV' | 'NONE';
  nfsMount: string;
  nfsReady: boolean;
};
type Saved = Options & Status;
type SettingsResult = { code: number; success: boolean; msg?: string; data?: Saved };

const managedTemplate = `apiVersion: v1
kind: Pod
metadata:
  name: flink-pod-template
  annotations:
    dinky.apache.org/job-logs: managed
spec:
  containers:
    - name: flink-main-container
`;
const t = (key: string) => l(`sys.logs.${key}`);
const required = () => ({ required: true, message: t('required') });
const timeoutRules = () => [
  required(),
  { type: 'integer' as const, min: 100, max: 120000, message: t('timeoutRange') }
];

// Allow-list editable properties. Credentials are never included in the form store.
const editable = (s: Options): Options => ({
  enabled: s.enabled,
  mode: s.mode,
  agentScheme: s.agentScheme,
  agentPort: s.agentPort,
  agentRoot: s.agentRoot,
  nfsClaim: s.nfsClaim ?? 'flink-logs',
  nfsSubdir: s.nfsSubdir ?? '',
  directoryTemplate: s.directoryTemplate,
  connectTimeoutMs: s.connectTimeoutMs,
  readTimeoutMs: s.readTimeoutMs
});

async function settingsRequest(signal: AbortSignal, values?: Options, agentToken = '') {
  const response = await fetch(`${API_CONSTANTS.JOB_LOG_FILES}/settings`, {
    credentials: 'same-origin',
    cache: 'no-store',
    signal,
    method: values ? 'POST' : 'GET',
    headers: values ? { 'Content-Type': 'application/json' } : undefined,
    body: values ? JSON.stringify({ ...editable(values), agentToken }) : undefined
  });
  const result: SettingsResult | undefined = await response.json().catch(() => undefined);
  if (response.redirected || [401, 403].includes(response.status) || result?.code === 7) {
    throw new Error(t('forbidden'));
  }
  if (!response.ok || result?.success !== true || result.code !== RESPONSE_CODE.SUCCESS) {
    const reason = typeof result?.msg === 'string' ? result.msg : '';
    const safe = reason && !reason.includes('\n') && reason.length <= 240 &&
      (!agentToken || !reason.includes(agentToken)) && !/[a-zA-Z0-9._~+/=-]{32,}/.test(reason);
    throw new Error(safe ? reason : t(values ? 'failed' : 'loadError'));
  }
  if (!result.data || !['NFS', 'AGENT'].includes(result.data.mode)) {
    throw new Error(t(values ? 'failed' : 'loadError'));
  }
  return result.data;
}

export const HistoryLogConfig = () => {
  const [form] = Form.useForm<Options>();
  const [status, setStatus] = useState<Status>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);
  const [secretError, setSecretError] = useState('');
  const secret = useRef<HTMLInputElement>(null);
  const activeRequest = useRef<AbortController>();
  const mode = Form.useWatch('mode', form);
  const { token } = theme.useToken();

  const display = (s: Saved) => {
    form.setFieldsValue(editable(s));
    setStatus({
      tokenConfigured: s.tokenConfigured,
      tokenSource: s.tokenSource,
      nfsMount: s.nfsMount,
      nfsReady: s.nfsReady
    });
  };

  useEffect(() => {
    const controller = new AbortController();
    activeRequest.current = controller;
    setError('');
    setStatus(undefined);
    settingsRequest(controller.signal).then((s) => {
      if (!controller.signal.aborted) display(s);
    }).catch((e) => {
      if (!controller.signal.aborted) setError(e instanceof TypeError ? t('loadError') : e.message);
    });
    return () => activeRequest.current?.abort();
  }, [reload]);

  const clearSecret = () => {
    if (secret.current) secret.current.value = '';
    setSecretError('');
  };
  const save = async (values: Options) => {
    if (saving || !status) return;
    const credential = values.mode === 'AGENT' ? secret.current?.value || '' : '';
    if (credential && !/^[A-Za-z0-9._~+/=-]{32,512}$/.test(credential)) {
      setSecretError(t('tokenInvalid'));
      return;
    }
    if (values.enabled && values.mode === 'AGENT' && !credential && !status.tokenConfigured) {
      setSecretError(t('tokenRequired'));
      return;
    }
    clearSecret();
    setError('');
    setSaving(true);
    const controller = new AbortController();
    activeRequest.current = controller;
    try {
      const saved = await settingsRequest(controller.signal, values, credential);
      if (controller.signal.aborted) return;
      display(saved);
      message.success(t('saved'));
    } catch (e) {
      if (!controller.signal.aborted) {
        const reason = e instanceof Error && !(e instanceof TypeError) ? e.message : t('failed');
        setError(reason);
        message.error(reason);
      }
    } finally {
      if (!controller.signal.aborted) setSaving(false);
    }
  };

  return (
    <Form form={form} layout='vertical' onFinish={save} disabled={saving}
      onFinishFailed={({ errorFields }) => {
        const key = String(errorFields[0]?.name[0] ?? '');
        if (key === 'nfsClaim' || key === 'nfsSubdir') {
          clearSecret();
          form.setFieldValue('mode', 'NFS');
        } else if (key !== 'directoryTemplate') {
          form.setFieldValue('mode', 'AGENT');
        }
      }}
      autoComplete='off' style={{ maxWidth: 1024, padding: '8px 16px' }}>
      <Space wrap>
        <Typography.Text strong>{t('title')}</Typography.Text>
        <Tag color='error'>{l('sys.setting.tag.system')}</Tag>
        <Tag color='processing'>{l('sys.setting.tag.extend')}</Tag>
      </Space>
      <Typography.Paragraph type='secondary' style={{ margin: '8px 0 20px' }}>
        {t('intro')}
      </Typography.Paragraph>
      {error && (
        <Alert style={{ marginBottom: 16 }} showIcon type='error' message={error}
          action={<Button icon={<ReloadOutlined />} onClick={() => {
            clearSecret();
            setReload((n) => n + 1);
          }}>{t('reload')}</Button>} />
      )}
      {!status && !error && <Spin />}
      {status && (
        <>
          <Row gutter={24}>
            <Col xs={24} sm={8}>
              <Form.Item name='enabled' label={t('enabled')} valuePropName='checked'>
                <Switch {...SWITCH_OPTIONS()} />
              </Form.Item>
            </Col>
            <Col xs={24} sm={16}>
              <Form.Item name='mode' label={t('mode')} rules={[required()]}>
                <Radio.Group buttonStyle='solid' onChange={clearSecret}>
                  <Radio.Button value='AGENT'>{t('agent')}</Radio.Button>
                  <Radio.Button value='NFS'>{t('nfs')}</Radio.Button>
                </Radio.Group>
              </Form.Item>
            </Col>
          </Row>
          <div hidden={mode === 'NFS'}>
            <Typography.Paragraph type='secondary'>{t('agentHelp')}</Typography.Paragraph>
            <Row gutter={20}>
              <Col xs={24} sm={6}>
                <Form.Item label={t('scheme')} name='agentScheme' rules={[required()]}>
                  <Radio.Group>
                    <Radio.Button value='http'>HTTP</Radio.Button>
                    <Radio.Button value='https'>HTTPS</Radio.Button>
                  </Radio.Group>
                </Form.Item>
              </Col>
              <Col xs={24} sm={6}>
                <Form.Item label={t('port')} name='agentPort' rules={[
                  required(), { type: 'integer', min: 1, max: 65535, message: t('portRange') }
                ]}><InputNumber style={{width: '100%'}} min={1} max={65535} /></Form.Item>
              </Col>
              <Col xs={24} sm={12}>
                <Form.Item label={t('root')} name='agentRoot' rules={[required()]}>
                  <Input placeholder='/data/flink-logs' />
                </Form.Item>
              </Col>
            </Row>
            <Row gutter={20}>
              <Col xs={24} sm={12}>
                <Form.Item label={
                  <Space>
                    {t('token')}
                    <Tag color={status.tokenConfigured ? 'green' : 'default'}>{t(status.tokenSource)}</Tag>
                  </Space>
                } validateStatus={secretError ? 'error' : undefined} help={secretError || t('tokenHelp')}>
                  <input ref={secret} type='password' autoComplete='new-password' aria-label={t('token')}
                    onChange={() => setSecretError('')} disabled={saving || mode === 'NFS'}
                    placeholder={t('tokenPlaceholder')} style={{
                      width: '100%', padding: '4px 11px', height: token.controlHeight, borderRadius: token.borderRadius,
                      color: token.colorText, background: token.colorBgContainer,
                      border: `1px solid ${secretError ? token.colorError : token.colorBorder}`
                    }} />
                </Form.Item>
              </Col>
              <Col xs={24} sm={6}>
                <Form.Item label={t('connect')} name='connectTimeoutMs' rules={timeoutRules()}>
                  <InputNumber style={{width: '100%'}} min={100} max={120000} addonAfter='ms' />
                </Form.Item>
              </Col>
              <Col xs={24} sm={6}>
                <Form.Item label={t('read')} name='readTimeoutMs' rules={timeoutRules()}>
                  <InputNumber style={{width: '100%'}} min={100} max={120000} addonAfter='ms' />
                </Form.Item>
              </Col>
            </Row>
          </div>
          <div hidden={mode !== 'NFS'}>
            <Typography.Paragraph type='secondary'>{t('nfsHelp')}</Typography.Paragraph>
            <Row gutter={20}>
              <Col xs={24} sm={8}>
                <Form.Item label={t('mount')}>
                  <Space wrap>
                    <Typography.Text code>{status.nfsMount || t('noMount')}</Typography.Text>
                    <Tag color={status.nfsReady ? 'success' : 'warning'}>
                      {t(status.nfsReady ? 'ready' : 'notReady')}
                    </Tag>
                  </Space>
                </Form.Item>
              </Col>
              <Col xs={24} sm={8}>
                <Form.Item label={t('claim')} name='nfsClaim' rules={[required()]}>
                  <Input placeholder='flink-logs' />
                </Form.Item>
              </Col>
              <Col xs={24} sm={8}>
                <Form.Item label={t('subdir')} name='nfsSubdir' extra={t('subdirHelp')}
                  rules={[{ pattern: /^(?!\/)(?!.*(?:^|\/)\.{1,2}(?:\/|$))[^\\]*$/, message: t('invalidSubdir') }]}>
                  <Input allowClear />
                </Form.Item>
              </Col>
            </Row>
          </div>
          <Form.Item name='directoryTemplate' label={t('template')}
            extra={l('sys.logs.templateHelp', '', { required: '{uid}', extras: '{app}, {pod}, {namespace}' })}
            rules={[required(), {pattern: /\{uid\}/, message: t('badTemplate')}]}>
            <Input placeholder='{app}/{uid}_{pod}' />
          </Form.Item>
          <Space wrap style={{ marginBottom: 16 }}>
            <Button type='primary' icon={<SaveOutlined />} loading={saving} htmlType='submit'>{t('save')}</Button>
            <Button icon={<ReloadOutlined />} onClick={() => {
              clearSecret();
              setReload((n) => n + 1);
            }}>{t('reload')}</Button>
          </Space>
          <div style={{ borderTop: `1px solid ${token.colorBorderSecondary}`, paddingTop: 16 }}>
            <Space wrap size='large'>
              <Typography.Text strong>{t('podTitle')}</Typography.Text>
              <Button size='small' icon={<CopyOutlined />} onClick={() => handleCopyToClipboard(managedTemplate)}>
                {t('copy')}
              </Button>
            </Space>
            <Typography.Paragraph style={{margin: '10px 0 6px'}}>
              {t('templateNote')} <Typography.Text code copyable>dinky.apache.org/job-logs: managed</Typography.Text>
            </Typography.Paragraph>
            <Typography.Text type='secondary'>{t('conflict')}</Typography.Text>
          </div>
        </>
      )}
    </Form>
  );
};
