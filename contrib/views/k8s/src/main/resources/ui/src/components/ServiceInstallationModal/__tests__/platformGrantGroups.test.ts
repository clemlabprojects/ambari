/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import * as fs from 'fs';
import * as path from 'path';
import {
  platformGrantGroupFields, seedPlatformGrantGroups, withPlatformGrantGroupFields,
} from '../platformGrantGroups';

const trino = JSON.parse(fs.readFileSync(path.join(__dirname, '../../../../../KDPS/services/TRINO/service.json'), 'utf8'));

describe('Groups of people of the platform grants on Upgrade/Config', () => {
  it('reads the group fields of the definition', () => {
    expect(platformGrantGroupFields(trino)).toEqual([{ input: 'people', field: 'ui_trino_people_groups' }]);
    expect(platformGrantGroupFields({})).toEqual([]);
  });

  it('shows the groups of the last deploy in a blank field, never over what is typed', () => {
    const form: any = {};
    seedPlatformGrantGroups(trino, form, { people: ['analysts', 'data-engineers'] });
    expect(form.ui_trino_people_groups).toBe('analysts, data-engineers');

    const typed: any = { ui_trino_people_groups: 'finance' };
    seedPlatformGrantGroups(trino, typed, { people: ['analysts'] });
    expect(typed.ui_trino_people_groups).toBe('finance');

    const none: any = {};
    seedPlatformGrantGroups(trino, none, { people: [] });
    expect(none.ui_trino_people_groups).toBeUndefined();
  });

  it('sends an emptied field as empty, so that it means nobody', () => {
    expect(withPlatformGrantGroupFields(trino, { releaseName: 'trino' })).toEqual(
      { releaseName: 'trino', ui_trino_people_groups: '' });
    expect(withPlatformGrantGroupFields(trino, { ui_trino_people_groups: 'analysts' }).ui_trino_people_groups)
      .toBe('analysts');
  });
});
