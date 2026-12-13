import { hiveUrlProblem, hiveWriteErrors, hiveWriteWarnings, withFieldErrors, withFieldWarnings } from '../hiveWarehouse';

const trino = require('../../../../../KDPS/services/TRINO/service.json');

describe('the Hive warehouse locations a write right can be given on', () => {
  it('follows the server rule (CommandServiceHiveReadGrantTest)', () => {
    expect(hiveUrlProblem('hdfs://ns1/warehouse/tablespace/managed/hive')).toBeNull();
    expect(hiveUrlProblem('ofs://ozone1/hive/warehouse')).toBeNull();
    expect(hiveUrlProblem('hdfs://ns1/warehouse/tablespace/managed/hive/')).toBeNull();
    for (const refused of ['hdfs://ns1/', 'hdfs://ns1', 'hdfs://ns1/warehouse', '/warehouse/tablespace/hive',
      'hdfs://ns1/warehouse/*', 'hdfs://ns1/a/../b/c', 'hdfs://ns1/my warehouse/hive', 's3a://bucket/a/b', '']) {
      expect(hiveUrlProblem(refused)).not.toBeNull();
    }
    expect(hiveUrlProblem('hdfs://ns1/warehouse')).toBe('it is too close to the root to grant');
    expect(hiveUrlProblem('s3a://bucket/a/b')).toBe('it is reached through s3a://, where KDPS gives no Ranger rights');
  });
});

describe("'Let Trino create and change tables in Hive' at Next on Chart Settings", () => {
  const ticked = { hiveCatalog: { enabled: true, allowWrites: true } };
  const ctx = (managed: string, external?: string) => ({ name: 'cdp-prod',
    resolvedFields: { 'hive.warehouseDir': managed, ...(external ? { 'hive.externalWarehouseDir': external } : {}) } });

  it('turns the box red, naming the location and why, when the context names one KDPS cannot give it', () => {
    const errors = hiveWriteErrors(trino, ctx('hdfs://ns1/warehouse', 'ofs://ozone1/hive/external'), ticked);
    expect(Object.keys(errors)).toEqual(['hiveCatalog.allowWrites']);
    expect(errors['hiveCatalog.allowWrites']).toContain("'hdfs://ns1/warehouse' (managed tables): it is too close to the root");
    expect(errors['hiveCatalog.allowWrites']).toContain("platform context 'cdp-prod'");
    const shown = withFieldErrors(trino.form, errors)!.flatMap((g: any) => g.fields || [])
      .find((f: any) => f.name === 'hiveCatalog.allowWrites');
    expect(shown.error).toBe(errors['hiveCatalog.allowWrites']);
  });

  it('says nothing unticked, with the catalog off, with fit locations, or one the context does not name', () => {
    expect(hiveWriteErrors(trino, ctx('hdfs://ns1/warehouse'), { hiveCatalog: { enabled: true, allowWrites: false } })).toEqual({});
    expect(hiveWriteErrors(trino, ctx('hdfs://ns1/warehouse'), { hiveCatalog: { enabled: false, allowWrites: true } })).toEqual({});
    expect(hiveWriteErrors(trino, ctx('hdfs://ns1/warehouse/tablespace/managed/hive'), ticked)).toEqual({});
    expect(hiveWriteErrors(trino, { name: 'x', resolvedFields: {} }, ticked)).toEqual({});
    expect(withFieldErrors(trino.form, {})).toBe(trino.form);
  });

  it('names the box and its step, as the text is also shown at the Deploy click (review 16, R11-5)', () => {
    const external = { name: 'cdp-prod', kind: 'EXTERNAL', resolvedFields: { 'hive.warehouseDir': 'hdfs://ns1/warehouse' } };
    const text = hiveWriteErrors(trino, external, ticked)['hiveCatalog.allowWrites'];
    expect(text).toContain("Untick 'Let Trino create and change tables in Hive' (Chart Settings step)");
    expect(text).toContain("on the platform context 'cdp-prod' (hive.warehouseDir)");
    expect(text).not.toContain('Untick this');
    // On the managed cluster the location is Hive's own setting in Ambari.
    const managed = hiveWriteErrors(trino, { ...external, kind: 'MANAGED' }, ticked)['hiveCatalog.allowWrites'];
    expect(managed).toContain("in Hive's configuration in Ambari (hive-site/hive.metastore.warehouse.dir)");
  });
});

describe('Hive writes ticked on a context that names no warehouse location (review 16, R11-6)', () => {
  const ticked = { hiveCatalog: { enabled: true, allowWrites: true } };

  it('says plainly under the box that no location right will be given, and refuses nothing', () => {
    const none = { name: 'ext', kind: 'EXTERNAL', resolvedFields: {} };
    expect(hiveWriteErrors(trino, none, ticked)).toEqual({});
    const warning = hiveWriteWarnings(trino, none, ticked)['hiveCatalog.allowWrites'];
    expect(warning).toContain("The platform context 'ext' names no Hive warehouse location for managed tables"
      + ' (hive.warehouseDir) or external tables (hive.externalWarehouseDir)');
    expect(warning).toContain('no write right will be given on a location');
    const shown = withFieldWarnings(trino.form, { 'hiveCatalog.allowWrites': warning })!.flatMap((g: any) => g.fields || [])
      .find((f: any) => f.name === 'hiveCatalog.allowWrites');
    expect(shown.warning).toBe(warning);
    // One of the two named: said for the other.
    expect(hiveWriteWarnings(trino, { ...none, resolvedFields: { 'hive.warehouseDir': 'hdfs://ns1/wh/managed/hive' } },
      ticked)['hiveCatalog.allowWrites']).toContain('for external tables (hive.externalWarehouseDir):');
  });

  it('says nothing unticked, with the catalog off, or with both locations named', () => {
    const none = { name: 'ext', kind: 'EXTERNAL', resolvedFields: {} };
    expect(hiveWriteWarnings(trino, none, { hiveCatalog: { enabled: true, allowWrites: false } })).toEqual({});
    expect(hiveWriteWarnings(trino, none, { hiveCatalog: { enabled: false, allowWrites: true } })).toEqual({});
    expect(hiveWriteWarnings(trino, { ...none, resolvedFields: { 'hive.warehouseDir': 'hdfs://a/b/c',
      'hive.externalWarehouseDir': 'hdfs://a/b/d' } }, ticked)).toEqual({});
    expect(withFieldWarnings(trino.form, {})).toBe(trino.form);
  });
});
