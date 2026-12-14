/*
 * Copyright 2023 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package api.routing

import api.config.MockAppConfig
import api.controllers.RequestContext.CorrelationIdKey
import api.models.errors.{InvalidAcceptHeaderError, UnsupportedVersionError}
import api.utils.{MockIdGenerator, UnitSpec}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.util.ByteString
import org.scalatest.Inside
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.http.{HttpConfiguration, HttpErrorHandler, HttpFilters}
import play.api.mvc.*
import play.api.libs.streams.Accumulator
import play.api.routing.Router
import play.api.test.FakeRequest
import play.api.test.Helpers.*

import scala.concurrent.Future

class VersionRoutingRequestHandlerSpec extends UnitSpec with Inside with MockAppConfig with MockIdGenerator with GuiceOneAppPerSuite {
  test =>

  implicit private val actorSystem: ActorSystem = ActorSystem("test")

  val actionBuilder: DefaultActionBuilder = app.injector.instanceOf[DefaultActionBuilder]

  import play.api.mvc.Handler
  import play.api.routing.sird.*

  object DefaultHandler extends Handler
  object V3Handler      extends Handler
  object V4Handler      extends Handler
  object V7Handler      extends Handler

  private val defaultRouter = Router.from { case GET(p"") =>
    DefaultHandler
  }

  private val v3Router = Router.from { case GET(p"/v3") =>
    V3Handler
  }

  private val v4Router = Router.from { case GET(p"/v4") =>
    V4Handler
  }

  private val v7Router = Router.from { case GET(p"/v7") =>
    V7Handler
  }

  private val routingMap = new VersionRoutingMap {
    override val defaultRouter: Router     = test.defaultRouter
    override val map: Map[Version, Router] = Map(Version3 -> v3Router, Version4 -> v4Router, Version7 -> v7Router)
  }

  "Given a request that end with a trailing slash, and no version header" when {

    "the handler is found" should {
      "use it" in new Test {
        val maybeAcceptHeader: Option[String] = None

        MockedAppConfig
          .endpointsEnabled(Version3)
          .returns(true)
          .anyNumberOfTimes()

        val result: Option[Handler] = requestHandler.routeRequest(buildRequest("/"))
        result shouldBe Some(DefaultHandler)
      }
    }

    "the handler isn't found" should {
      "try without the trailing slash" in new Test {
        val maybeAcceptHeader: Option[String] = None
        MockedAppConfig.endpointsEnabled(Version3).returns(true).anyNumberOfTimes()

        val result: Option[Handler] = requestHandler.routeRequest(buildRequest(""))
        result shouldBe Some(DefaultHandler)
      }
    }
  }

  "Routing request with a valid version header" should {
    handleWithVersionRoutes("/v3", V3Handler, Version3)
  }

  "Routing request with another valid version header" should {
    handleWithVersionRoutes("/v4", V4Handler, Version4)
  }

  private def handleWithVersionRoutes(path: String, handler: Handler, version: Version): Unit = {

    withClue("request ends with a trailing slash...") {
      new Test {
        val maybeAcceptHeader: Option[String] = Some(s"application/vnd.hmrc.$version+json")
        MockedAppConfig.endpointsEnabled(version).returns(true).anyNumberOfTimes()

        val result: Option[Handler] = requestHandler.routeRequest(buildRequest(s"$path/"))
        result shouldBe Some(handler)
      }
    }
    withClue("request doesn't end with a trailing slash...") {
      new Test {
        val maybeAcceptHeader: Option[String] = Some(s"application/vnd.hmrc.$version+json")
        MockedAppConfig.endpointsEnabled(version).returns(true).anyNumberOfTimes()

        val result: Option[Handler] = requestHandler.routeRequest(buildRequest(s"$path"))
        result shouldBe Some(handler)
      }
    }
  }

  "Routing requests to non-default router with no version" should {

    "return 406" in new Test {
      val maybeAcceptHeader: Option[String] = None

      private val request = buildRequest("/v1")

      inside(requestHandler.handlerForRequest(request)) { case (updatedRequest: RequestHeader, ea: EssentialAction) =>
        updatedRequest.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)

        val result: Accumulator[ByteString, Result] = ea.apply(updatedRequest)

        status(result) shouldBe NOT_ACCEPTABLE
        header("X-CorrelationId", result) shouldBe Some(correlationId)
        contentAsJson(result) shouldBe InvalidAcceptHeaderError.asJson
      }
    }
  }

  "Routing requests with unsupported version" should {

    "return 404" in new Test {
      val maybeAcceptHeader: Option[String] = Some("application/vnd.hmrc.5.0+json")

      private val request = buildRequest("/v1")

      inside(requestHandler.handlerForRequest(request)) { case (updatedRequest: RequestHeader, ea: EssentialAction) =>
        updatedRequest.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)

        val result: Accumulator[ByteString, Result] = ea.apply(updatedRequest)

        status(result) shouldBe NOT_FOUND
        header("X-CorrelationId", result) shouldBe Some(correlationId)
        contentAsJson(result) shouldBe UnsupportedVersionError.asJson
      }
    }
  }

  "Attaching correlation ID to the request attribute" should {
    "attach the generated correlation ID to the returned RequestHeader and pass it to routing" in new Test {
      val maybeAcceptHeader: Option[String] = Some("application/vnd.hmrc.7.0+json")

      private val capturingRouter = Router.from { case req @ GET(p"/v7") =>
        req.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)
        V7Handler
      }

      override protected val routingMap: VersionRoutingMap = new VersionRoutingMap {
        override val defaultRouter: Router     = test.defaultRouter
        override val map: Map[Version, Router] = Map(Version7 -> capturingRouter)
      }

      MockedAppConfig.endpointsEnabled(Version7).returns(true).anyNumberOfTimes()

      val (updatedRequest, handler): (RequestHeader, Handler) = requestHandler.handlerForRequest(buildRequest("/v7"))

      updatedRequest.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)
      handler shouldBe V7Handler
    }

    "pass the request with CorrelationIdKey attached to the errorHandler when route is not found" in new Test {
      val maybeAcceptHeader: Option[String] = Some("application/vnd.hmrc.7.0+json")

      MockedAppConfig.endpointsEnabled(Version7).returns(true).anyNumberOfTimes()

      (errorHandler.onClientError: (RequestHeader, Int, String) => Future[Result])
        .expects(*, *, *)
        .onCall { (req: RequestHeader, statusCode: Int, _: String) =>
          statusCode shouldBe NOT_FOUND
          req.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)
          Future.successful(Results.NotFound)
        }

      inside(requestHandler.handlerForRequest(buildRequest("/v7/unknown"))) { case (updatedRequest: RequestHeader, ea: EssentialAction) =>
        val result: Accumulator[ByteString, Result] = ea.apply(updatedRequest)
        status(result) shouldBe NOT_FOUND
      }
    }
  }

  "Routing requests with retired v2 version" when {

    "return 404 Not Found" in new Test {
      val maybeAcceptHeader: Option[String] = Some("application/vnd.hmrc.5.0+json")

      private val request = buildRequest("/v2")
      inside(requestHandler.routeRequest(request)) { case Some(action: EssentialAction) =>
        val result = action.apply(request)
        status(result) shouldBe NOT_FOUND
        contentAsJson(result) shouldBe UnsupportedVersionError.asJson
      }
    }
  }

  private abstract class Test {

    protected def maybeAcceptHeader: Option[String]

    protected val correlationId: String              = "routing-correlation-id"
    private val httpConfiguration: HttpConfiguration = HttpConfiguration("context")
    protected val errorHandler: HttpErrorHandler     = mock[HttpErrorHandler]
    private val filters: HttpFilters                 = mock[HttpFilters]

    (() => filters.filters).stubs().returns(Nil)

    protected val routingMap: VersionRoutingMap = test.routingMap

    MockedIdGenerator.generateCorrelationId.returns(correlationId).anyNumberOfTimes()

    protected lazy val requestHandler: VersionRoutingRequestHandler =
      new VersionRoutingRequestHandler(routingMap, errorHandler, httpConfiguration, mockAppConfig, filters, actionBuilder, mockIdGenerator)

    protected def buildRequest(path: String): RequestHeader =
      maybeAcceptHeader
        .foldLeft(FakeRequest("GET", path)) { (req, accept) =>
          req.withHeaders((ACCEPT, accept))
        }

  }

}
