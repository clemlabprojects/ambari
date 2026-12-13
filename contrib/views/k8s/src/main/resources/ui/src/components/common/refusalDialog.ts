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

import { Modal } from 'antd';
import { serverMessage } from '../../utils/serverMessage';

/** The server's sentence for a refused request, without the "Submit failed: <status>: " the deploy call puts first. */
export const refusalText = (e: unknown, fallback: string): string =>
  serverMessage(e, fallback).replace(/^Submit failed: \d+(: )?/, '').trim() || fallback;

/**
 * Says why a request was refused in a dialog that stays until the operator closes it (review 20, R13-3): a refusal
 * names what to change and on which step, which a toast gone after a few seconds does not leave the time to read.
 */
export const showRefusal = (title: string, e: unknown, fallback: string) =>
  Modal.error({ title, content: refusalText(e, fallback), width: 560 });
