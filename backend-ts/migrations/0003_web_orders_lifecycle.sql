-- Additive public checkout lifecycle. 0001 and 0002 remain unchanged.
ALTER TABLE web_orders ADD COLUMN expires_at TIMESTAMPTZ NOT NULL DEFAULT (now() + INTERVAL '45 minutes');
UPDATE web_orders SET expires_at = created_at + INTERVAL '45 minutes';
ALTER TABLE web_orders ADD COLUMN client_order_ref VARCHAR(80);
ALTER TABLE web_orders ADD COLUMN client_order_hash VARCHAR(64);
ALTER TABLE web_orders ADD CONSTRAINT web_orders_client_ref_check CHECK
    ((client_order_ref IS NULL AND client_order_hash IS NULL) OR
     (client_order_ref IS NOT NULL AND btrim(client_order_ref) <> '' AND client_order_hash IS NOT NULL AND client_order_hash ~ '^[0-9a-f]{64}$'));
CREATE UNIQUE INDEX web_orders_client_ref_idx ON web_orders(store_id, client_order_ref) WHERE client_order_ref IS NOT NULL;
CREATE INDEX web_orders_lifecycle_list_idx ON web_orders(store_id, status, created_at DESC, id DESC);
CREATE INDEX web_orders_pending_expiry_idx ON web_orders(store_id, expires_at) WHERE status = 'PENDIENTE_PAGO';

CREATE FUNCTION erp_guard_web_order() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (to_jsonb(NEW) - ARRAY['status','external_payment_ref','sale_id','paid_at'])
        IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['status','external_payment_ref','sale_id','paid_at']) THEN
        RAISE EXCEPTION 'Datos y snapshots del pedido web son inmutables';
    END IF;
    IF OLD.status='PENDIENTE_PAGO' AND NEW.status IN ('CANCELADO','EXPIRADO') THEN
        IF NEW.sale_id IS NOT NULL OR NEW.paid_at IS NOT NULL OR NEW.external_payment_ref IS NOT NULL THEN
            RAISE EXCEPTION 'Pedido pendiente no tiene efectos financieros';
        END IF;
    ELSIF OLD.status='PENDIENTE_PAGO' AND NEW.status='PAGADO_RESERVADO' THEN
        IF NEW.external_payment_ref IS NULL OR NEW.paid_at IS NULL OR NOT EXISTS (
            SELECT 1 FROM sales s WHERE s.id=NEW.sale_id AND s.store_id=NEW.store_id AND s.channel='WEB'
            AND s.status='COMPLETADA' AND s.total_cents=NEW.total_cents
        ) THEN RAISE EXCEPTION 'Pago web requiere venta WEB completada y monto exacto'; END IF;
    ELSIF (OLD.status='PAGADO_RESERVADO' AND NEW.status='LISTO_RECOJO')
       OR (OLD.status='LISTO_RECOJO' AND NEW.status='ENTREGADO') THEN
        IF NEW.sale_id IS DISTINCT FROM OLD.sale_id OR NEW.paid_at IS DISTINCT FROM OLD.paid_at
            OR NEW.external_payment_ref IS DISTINCT FROM OLD.external_payment_ref THEN
            RAISE EXCEPTION 'Referencia de pago web inmutable';
        END IF;
    ELSIF OLD.status IN ('PAGADO_RESERVADO','LISTO_RECOJO','ENTREGADO') AND NEW.status='CANCELADO' THEN
        IF NEW.sale_id IS DISTINCT FROM OLD.sale_id OR NEW.paid_at IS DISTINCT FROM OLD.paid_at
            OR NEW.external_payment_ref IS DISTINCT FROM OLD.external_payment_ref OR NOT EXISTS (
                SELECT 1 FROM sales WHERE id=OLD.sale_id AND status='ANULADA'
            ) THEN RAISE EXCEPTION 'Debe anular la venta vinculada para cancelar un pedido pagado'; END IF;
    ELSE RAISE EXCEPTION 'Transición de pedido web inválida';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER guard_web_order BEFORE UPDATE ON web_orders FOR EACH ROW EXECUTE FUNCTION erp_guard_web_order();
CREATE TRIGGER web_order_items_immutable BEFORE UPDATE OR DELETE ON web_order_items
    FOR EACH ROW EXECUTE FUNCTION erp_reject_mutation();

CREATE FUNCTION erp_cancel_order_after_web_sale_void() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.channel='WEB' AND OLD.status='COMPLETADA' AND NEW.status='ANULADA' THEN
        UPDATE web_orders SET status='CANCELADO' WHERE sale_id=NEW.id
            AND status IN ('PAGADO_RESERVADO','LISTO_RECOJO','ENTREGADO');
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER cancel_order_after_web_sale_void AFTER UPDATE ON sales
    FOR EACH ROW EXECUTE FUNCTION erp_cancel_order_after_web_sale_void();
