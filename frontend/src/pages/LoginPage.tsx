import { Alert, Button, Card, Form, Input, Typography } from 'antd';
import { useState } from 'react';
import { ApiError } from '../api/client';
import { useAuth } from '../auth/AuthContext';

interface LoginForm {
  tenantCode: string;
  username: string;
  password: string;
}

export default function LoginPage() {
  const { login, sessionExpired } = useAuth();
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const onFinish = async (v: LoginForm) => {
    setSubmitting(true);
    setError(null);
    try {
      await login(v.tenantCode.trim(), v.username.trim(), v.password);
    } catch (e) {
      if (e instanceof ApiError && e.status === 429) setError('Too many attempts. Please wait and try again.');
      else if (e instanceof ApiError && (e.status === 401 || e.status === 400))
        setError('Invalid tenant, username or password.');
      else setError('Sign-in is unavailable right now. Please try again later.');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div style={{ minHeight: '100vh', display: 'grid', placeItems: 'center', background: '#f5f7fa' }}>
      <Card style={{ width: 380 }}>
        <Typography.Title level={3} style={{ marginTop: 0 }}>
          PeopleMind AI
        </Typography.Title>
        <Typography.Paragraph type="secondary">Enterprise HR Knowledge &amp; Agent Platform</Typography.Paragraph>
        {sessionExpired && (
          <Alert type="info" showIcon style={{ marginBottom: 16 }} title="Your session ended. Please sign in again." />
        )}
        {error && <Alert type="error" showIcon role="alert" style={{ marginBottom: 16 }} title={error} />}
        <Form<LoginForm> layout="vertical" onFinish={(v) => void onFinish(v)} requiredMark={false}>
          <Form.Item label="Tenant Code" name="tenantCode" rules={[{ required: true, message: 'Tenant Code is required' }]}>
            <Input autoComplete="organization" />
          </Form.Item>
          <Form.Item label="Username" name="username" rules={[{ required: true, message: 'Username is required' }]}>
            <Input autoComplete="username" />
          </Form.Item>
          <Form.Item label="Password" name="password" rules={[{ required: true, message: 'Password is required' }]}>
            <Input.Password autoComplete="current-password" />
          </Form.Item>
          <Button type="primary" htmlType="submit" block loading={submitting}>
            Sign in
          </Button>
        </Form>
      </Card>
    </div>
  );
}
