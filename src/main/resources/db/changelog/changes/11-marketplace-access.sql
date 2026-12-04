--liquibase formatted sql

--changeset mineberries:018-marketplace-access
INSERT INTO role (name, description) VALUES
    ('BUYER', 'Order goods'), ('SELLER', 'Offer goods'), ('ADMIN', 'Administer the marketplace')
ON CONFLICT (name) DO NOTHING;

INSERT INTO permission (code)
SELECT unnest(ARRAY[
    'order.create', 'order.view_own', 'order.track', 'order.cancel_own', 'order.confirm_receipt',
    'order.intake', 'order.p2p', 'order.force_complete', 'orders.view_all',
    'payment.view_own', 'payment.view_all', 'payout.view_own', 'notification.view_own',
    'profile.view_own', 'profile.edit_own', 'profile.delete_own',
    'user.view', 'user.edit', 'user.block', 'user.unblock',
    'role.view', 'role.manage', 'role.assign', 'permission.assign', 'admin.grant',
    'category.manage', 'item.create', 'item.edit', 'item.price.edit', 'item.deactivate',
    'warehouse.view', 'warehouse.manage', 'stock.view', 'stock.edit', 'inventory.view', 'inventory.run',
    'courier.view', 'courier.create', 'courier.deactivate',
    'dispute.open', 'dispute.view_own', 'dispute.attach', 'dispute.view_all',
    'dispute.take', 'dispute.resolve', 'dispute.reject', 'compensation.assign',
    'incident.view', 'incident.resolve', 'logs.view', 'admin_notification.view'
])
ON CONFLICT (code) DO NOTHING;

WITH policy(role_name, codes) AS (VALUES
    ('ACCOUNT_SELF_SERVICE', ARRAY['notification.view_own']),
    ('BUYER', ARRAY['order.create', 'order.view_own', 'order.track', 'order.cancel_own', 'order.confirm_receipt',
                    'payment.view_own', 'dispute.open', 'dispute.view_own', 'dispute.attach']),
    ('SELLER', ARRAY['order.intake', 'order.p2p', 'order.view_own', 'order.track', 'order.cancel_own',
                     'payout.view_own', 'payment.view_own', 'dispute.open', 'dispute.view_own', 'dispute.attach']),
    ('ADMIN', ARRAY['orders.view_all', 'order.force_complete', 'payment.view_all', 'user.view', 'user.edit',
                    'user.block', 'user.unblock', 'role.view', 'role.manage', 'role.assign', 'permission.assign',
                    'admin.grant', 'category.manage', 'item.create', 'item.edit', 'item.price.edit',
                    'item.deactivate', 'warehouse.view', 'warehouse.manage', 'stock.view', 'stock.edit',
                    'inventory.view', 'inventory.run', 'courier.view', 'courier.create', 'courier.deactivate',
                    'dispute.view_all', 'dispute.take', 'dispute.resolve', 'dispute.reject', 'compensation.assign',
                    'incident.view', 'incident.resolve', 'logs.view', 'admin_notification.view',
                    'profile.view_own', 'profile.edit_own', 'profile.delete_own', 'notification.view_own'])
)
INSERT INTO role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id FROM policy
JOIN role r ON r.name = policy.role_name JOIN permission p ON p.code = ANY(policy.codes)
ON CONFLICT DO NOTHING;

CREATE INDEX idx_notification_owner_id ON notification (user_id, notification_id DESC);
CREATE INDEX idx_admin_notification_owner_id ON admin_notification (admin_id, notification_id DESC);
CREATE INDEX idx_system_log_created ON system_log (created_at, log_id);
CREATE INDEX idx_incident_created ON incident (created_at, incident_id);

-- Policy seeds can overlap pre-existing administrator grants; do not delete that data on rollback.
--rollback DROP INDEX idx_incident_created, idx_system_log_created, idx_admin_notification_owner_id, idx_notification_owner_id;
