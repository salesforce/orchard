/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */

package com.salesforce.mce.orchard.io.aws.resource

import scala.jdk.CollectionConverters.CollectionHasAsScala

import com.typesafe.config.ConfigFactory
import org.scalatest.wordspec.AnyWordSpec
import software.amazon.awssdk.services.ec2.model.{ResourceType, TagSpecification}

import com.salesforce.mce.orchard.io.aws.ProviderSettings

/**
 * Tag specifications sent with RunInstances: with volume tagging enabled, the instance and its EBS
 * volumes get the same tags.
 */
class Ec2ResourceSpec extends AnyWordSpec {

  private val callerTags = Seq(AwsTag("team", "data"), AwsTag("env", "test"))

  private def tagMap(spec: TagSpecification): Map[String, String] =
    spec.tags().asScala.map(t => t.key() -> t.value()).toMap

  "ProviderSettings" should {
    "leave volume tagging disabled by default" in {
      val config = ConfigFactory.defaultReference().getConfig("com.salesforce.mce.orchard.io")
      assert(!ProviderSettings(config).ec2TagVolumesEnabled)
    }
  }

  "Ec2Resource.tagSpecifications" should {

    "tag the instance and the volumes created at launch" in {
      val specs = Ec2Resource.tagSpecifications("my-instance", callerTags, tagVolumes = true)
      assert(specs.map(_.resourceType()) === Seq(ResourceType.INSTANCE, ResourceType.VOLUME))
    }

    "apply the instance tags, including Name, to the volumes" in {
      val expected = Map("team" -> "data", "env" -> "test", "Name" -> "my-instance")
      val specs = Ec2Resource.tagSpecifications("my-instance", callerTags, tagVolumes = true)
      assert(specs.map(tagMap) === Seq(expected, expected))
    }

    "apply only Name to the instance and the volumes when no tags are given" in {
      val specs = Ec2Resource.tagSpecifications("my-instance", Seq.empty, tagVolumes = true)
      val nameOnly = Map("Name" -> "my-instance")
      assert(specs.map(_.resourceType()) === Seq(ResourceType.INSTANCE, ResourceType.VOLUME))
      assert(specs.map(tagMap) === Seq(nameOnly, nameOnly))
    }

    "tag only the instance when volume tagging is disabled" in {
      val specs = Ec2Resource.tagSpecifications("my-instance", callerTags, tagVolumes = false)
      assert(specs.map(_.resourceType()) === Seq(ResourceType.INSTANCE))
      assert(tagMap(specs.head) === Map("team" -> "data", "env" -> "test", "Name" -> "my-instance"))
    }
  }
}
