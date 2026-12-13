import { recordedOptionFields, seedRecordedOptions, withConfigurationRightLocks, configurationRightReason,
  applicabilityReason, withApplicabilityLocks, inapplicableOptions } from '../recordedOptions';

const trino = require('../../../../../KDPS/services/TRINO/service.json');

describe('options recorded with the release', () => {
  it('lists the Trino options the server records', () => {
    expect(recordedOptionFields(trino.form).sort()).toEqual(['hiveCatalog.allowWrites', 'icebergCatalog.polarisRealmHeaderOff']);
  });

  it('Upgrade/Config shows each option as recorded, and leaves one never recorded at its default', () => {
    const form: any = { hiveCatalog: { enabled: true, allowWrites: false }, icebergCatalog: { enabled: true } };
    seedRecordedOptions(trino.form, form, { 'hiveCatalog.allowWrites': true });
    expect(form.hiveCatalog.allowWrites).toBe(true);
    expect(form.icebergCatalog.polarisRealmHeaderOff).toBeUndefined();
    seedRecordedOptions(trino.form, form, { 'hiveCatalog.allowWrites': false, 'icebergCatalog.polarisRealmHeaderOff': true });
    expect(form.hiveCatalog.allowWrites).toBe(false);
    expect(form.icebergCatalog.polarisRealmHeaderOff).toBe(true);
  });
});

describe('the configuration right', () => {
  const writes = () => trino.form.flatMap((g: any) => g.fields || []).find((x: any) => x.name === 'hiveCatalog.allowWrites');

  it('greys Hive writes, with the reason, for a deploy-only user on a context whose Ranger administrator KDPS stores', () => {
    const locked = withConfigurationRightLocks(trino.form, { canConfigure: false, rangerAdminStored: true })!;
    const f = locked.flatMap((g: any) => g.fields || []).find((x: any) => x.name === 'hiveCatalog.allowWrites');
    expect(f.disabled).toBe(true);
    expect(f.notice).toContain('Only a KDPS administrator');
    expect(writes().disabled).toBeUndefined(); // the definition itself is not changed
  });

  it('leaves the form as it is for an administrator, or where the Ambari server acts', () => {
    expect(withConfigurationRightLocks(trino.form, { canConfigure: true, rangerAdminStored: true })).toBe(trino.form);
    expect(withConfigurationRightLocks(trino.form, { canConfigure: false, rangerAdminStored: false })).toBe(trino.form);
    expect(configurationRightReason({ name: 'x' }, { canConfigure: false, rangerAdminStored: true })).toBeUndefined();
  });
});

describe("the Polaris option where KDPS cannot turn the realm header requirement off", () => {
  const field = () => trino.form.flatMap((g: any) => g.fields || [])
    .find((x: any) => x.name === 'icebergCatalog.polarisRealmHeaderOff');
  const managed = { name: 'managed', kind: 'MANAGED',
    resolvedFields: { 'polaris.restUri': 'https://polaris.example.com:8181/api/catalog', 'polaris.realms': 'POLARIS' } };
  const form = { icebergCatalog: { enabled: true, polarisRealmHeaderOff: true } };

  it('is open on the managed cluster with one realm and the context\'s REST URI, typed again or not', () => {
    expect(applicabilityReason(field(), managed, form)).toBeUndefined();
    expect(applicabilityReason(field(), managed, { icebergCatalog: { restUri: 'https://POLARIS.example.com:8181/api/catalog/' } }))
      .toBeUndefined();
    expect(withApplicabilityLocks(trino.form, managed, form)).toBe(trino.form);
  });

  it('is greyed, with the reason, on another context, without Polaris, with several realms, or for another Polaris', () => {
    expect(applicabilityReason(field(), { name: 'cdp-prod', kind: 'EXTERNAL', resolvedFields: managed.resolvedFields }, form))
      .toContain("platform context 'cdp-prod'");
    expect(applicabilityReason(field(), { kind: 'MANAGED', resolvedFields: {} }, form)).toContain('has no Polaris');
    expect(applicabilityReason(field(), { kind: 'MANAGED',
      resolvedFields: { ...managed.resolvedFields, 'polaris.realms': 'POLARIS,FINANCE' } }, form))
      .toContain('several realms (POLARIS, FINANCE)');
    const elsewhere = { icebergCatalog: { enabled: true, polarisRealmHeaderOff: true,
      restUri: 'https://polaris.other.example.com/api/catalog' } };
    expect(applicabilityReason(field(), managed, elsewhere)).toContain('not the platform context');

    const locked = withApplicabilityLocks(trino.form, { kind: 'MANAGED', resolvedFields: {} }, form)!;
    const f = locked.flatMap((g: any) => g.fields || []).find((x: any) => x.name === 'icebergCatalog.polarisRealmHeaderOff');
    expect(f.disabled).toBe(true);
    expect(f.notice).toContain('has no Polaris');
    expect(field().disabled).toBeUndefined();
    expect(inapplicableOptions(trino.form, { kind: 'MANAGED', resolvedFields: {} }, form))
      .toEqual(['icebergCatalog.polarisRealmHeaderOff']);
  });

  it('is left alone while the wizard does not know the context yet', () => {
    expect(applicabilityReason(field(), null, form)).toBeUndefined();
  });

  it('is greyed saying so, and never unticked, when the context\'s Polaris could not be read just now (R11-8)', () => {
    const unread = { name: 'managed', kind: 'MANAGED', resolvedFields: {}, unreadFields: ['polaris.restUri', 'polaris.realms'] };
    expect(applicabilityReason(field(), unread, form)).toContain('could not be read just now');
    expect(applicabilityReason(field(), unread, form)).not.toContain('has no Polaris');
    const f = withApplicabilityLocks(trino.form, unread, form)!.flatMap((g: any) => g.fields || [])
      .find((x: any) => x.name === 'icebergCatalog.polarisRealmHeaderOff');
    expect(f.disabled).toBe(true);
    expect(inapplicableOptions(trino.form, unread, form)).toEqual([]);
    // Realms alone unread: whether several realms are served is not known either.
    const realmsUnread = { ...managed, unreadFields: ['polaris.realms'] };
    expect(applicabilityReason(field(), realmsUnread, form)).toContain('could not be read just now');
    expect(inapplicableOptions(trino.form, realmsUnread, form)).toEqual([]);
  });
});
