/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */

package com.salesforce.mce.orchard.io

import scala.collection.concurrent.TrieMap

import play.api.libs.json.{JsResult, JsSuccess}

// test-only resource type; ResourceIO.apply resolves it by name via reflection, tests register
// the ResourceIO to hand back under a resource name
object StubResource {

  private val registry = TrieMap.empty[String, ResourceIO]

  def register(resourceName: String, io: ResourceIO): Unit = registry.update(resourceName, io)

  def decode(conf: ResourceIO.Conf): JsResult[ResourceIO] = JsSuccess(registry(conf.resourceName))

}
